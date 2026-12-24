package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.EpisodeDto
import com.lagradost.macos.models.SearchResultDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TitleMatcherTest {
    private fun result(name: String, type: String = "Movie", year: Int? = null) =
        SearchResultDto(name = name, url = "https://example.org/page", provider = "p", type = type, year = year)

    private fun pickMatch(info: TitleInfo, wanted: Set<String>, results: List<SearchResultDto>) =
        pickMatches(info, wanted, results, nearNeedsYear = false).firstOrNull()

    @Test
    fun `exact match beats fuzzy match`() {
        val info = TitleInfo(listOf("Inception"), 2010)
        val picked = pickMatch(info, wantedTypes("movie"), listOf(result("Inceptionn", year = 2010), result("Inception (2010)", year = 2010)))
        assertEquals("Inception (2010)", picked?.name)
    }

    @Test
    fun `fuzzy match above threshold is accepted`() {
        val info = TitleInfo(listOf("The Shawshank Redemption"), 1994)
        val picked = pickMatch(info, wantedTypes("movie"), listOf(result("Shawshank Redemption", year = 1994)))
        assertEquals("Shawshank Redemption", picked?.name)
    }

    @Test
    fun `fuzzy match below threshold is discarded`() {
        val info = TitleInfo(listOf("Inception"), 2010)
        assertNull(pickMatch(info, wantedTypes("movie"), listOf(result("Incepti", year = 2010))))
    }

    @Test
    fun `remake years apart lose to exact year`() {
        val info = TitleInfo(listOf("Inception"), 2010)
        val picked = pickMatch(info, wantedTypes("movie"), listOf(result("Inception", year = 2020), result("Inception", year = 2010)))
        assertEquals(2010, picked?.year)
    }

    @Test
    fun `a near name with other numbers is the film only in the same year`() {
        // Kinoger's name for it; TMDB's German title leaves out the 2.
        val info = TitleInfo(listOf("Violent Night - Eine Tödliche Bescherung", "Violent Night 2"), 2026)
        assertEquals("https://example.org/page", pickMatch(info, wantedTypes("movie"), listOf(result("Violent Night 2-Eine tödliche Bescherung", year = 2026)))?.url)
        assertNull(pickMatch(info, wantedTypes("movie"), listOf(result("Violent Night 2-Eine tödliche Bescherung", year = 2025))))
        assertNull(pickMatch(info, wantedTypes("movie"), listOf(result("Violent Night 2-Eine tödliche Bescherung", year = null))))
        // Kinoger gives the year only in the name, followed by a label.
        assertEquals("https://example.org/page", pickMatch(info, wantedTypes("movie"), listOf(result("Violent Night 2-Eine tödliche Bescherung (2026) Film")))?.url)
        assertNull(pickMatch(info, wantedTypes("movie"), listOf(result("Violent Night (2022) Film"))))
        // Kinoger calls every search result a series.
        assertEquals("https://example.org/page", pickMatch(info, wantedTypes("movie"), listOf(result("Violent Night 2-Eine tödliche Bescherung (2026)", type = "TvSeries")))?.url)
        assertNull(pickMatch(info, wantedTypes("movie"), listOf(result("Violent Night 2-Eine tödliche Bescherung", type = "TvSeries"))))
    }

    @Test
    fun `a sequel is not the film even when the provider gives no year`() {
        val info = TitleInfo(listOf("Spider-Man"), 2002)
        val sequel = SearchResultDto(name = "Spider-Man 2", url = "u", provider = "p", type = "Movie", year = null)
        assertNull(pickMatch(info, wantedTypes("movie"), listOf(sequel)))
        val exact = SearchResultDto(name = "Spider-Man", url = "u2", provider = "p", type = "Movie", year = null)
        assertEquals("u2", pickMatch(info, wantedTypes("movie"), listOf(sequel, exact))?.url)
    }

    @Test
    fun `wrong type counts only in the same year, and below the right type`() {
        val info = TitleInfo(listOf("Inception"), 2010)
        assertNull(pickMatch(info, wantedTypes("movie"), listOf(result("Inception", "TvSeries", 2011))))
        assertNull(pickMatch(info, wantedTypes("movie"), listOf(result("Inception", "TvSeries"))))
        val series = SearchResultDto(name = "Inception", url = "series", provider = "p", type = "TvSeries", year = 2010)
        val film = SearchResultDto(name = "Inception", url = "film", provider = "p", type = "Movie", year = 2010)
        assertEquals("series", pickMatch(info, wantedTypes("movie"), listOf(series))?.url)
        assertEquals("film", pickMatch(info, wantedTypes("movie"), listOf(series, film))?.url)
    }

    @Test
    fun `year off by one still matches`() {
        val info = TitleInfo(listOf("Inception"), 2010)
        val picked = pickMatch(info, wantedTypes("movie"), listOf(result("Inception", year = 2011)))
        assertEquals(2011, picked?.year)
    }

    @Test
    fun `an accent makes no other title, however short the name`() {
        for ((name, listed) in listOf("Shōgun" to "Shogun (2024)", "Élite" to "Elite", "Pokémon" to "POKEMON")) {
            assertEquals(listed, pickMatch(TitleInfo(listOf(name), 2024), wantedTypes("series"), listOf(result(listed, "TvSeries")))?.name)
        }
        assertEquals("進撃の巨人", normalize("進撃の巨人"))
    }

    @Test
    fun `a year written twice counts as that year`() {
        val info = TitleInfo(listOf("The Lion King"), 2019)
        assertNull(pickMatch(info, wantedTypes("movie"), listOf(result("The Lion King", year = 19941994))))
        assertEquals(20192019, pickMatch(info, wantedTypes("movie"), listOf(result("The Lion King"), result("The Lion King", year = 20192019)))?.year)
        assertEquals(listOf(true, false, false), listOf(19941994, 20192019, 0).map { isAnotherYear(it, 2019) })
    }

    @Test
    fun `a series of a nearly equal name counts only in a year close by, an anime also without one`() {
        fun found(name: String, listed: SearchResultDto) =
            pickMatches(TitleInfo(listOf(name), 2020), wantedTypes("series"), listOf(listed), nearNeedsYear = true).isNotEmpty()
        assertFalse(found("The Outsider", result("The Outsiders", "TvSeries")))
        assertFalse(found("The Outsider", result("The Outsiders", "TvSeries", 1990)))
        assertTrue(found("The Outsider", result("The Outsiders", "TvSeries", 2020)))
        assertTrue(found("The Outsider", result("The Outsider", "TvSeries")))
        assertTrue(found("Haikyuu!!", result("Haikyu!!", "Anime")))
    }

    private fun details(eps: List<EpisodeDto>) =
        DetailsDto(provider = "p", url = "https://example.org/page", name = "S", type = "TvSeries", episodes = eps)

    private fun ep(data: String, season: Int? = null, episode: Int? = null, audio: String? = null) =
        EpisodeDto(data = data, season = season, episode = episode, audio = audio)

    @Test
    fun `sub audio is preferred for exact season and episode`() {
        val d = details(listOf(ep("dub", 2, 3, "dub"), ep("sub", 2, 3, "sub"), ep("none", 2, 3)))
        assertEquals("sub", pickEpisode(d, 2, 3)?.data)
    }

    @Test
    fun `seasonless list falls back for season one`() {
        val d = details(listOf(ep("e1", episode = 1), ep("e2", episode = 2)))
        assertEquals("e2", pickEpisode(d, 1, 2)?.data)
        assertNull(pickEpisode(d, 1, 3))
    }

    @Test
    fun `missing season is null`() {
        val d = details(listOf(ep("e1", 1, 1)))
        assertNull(pickEpisode(d, 2, 1))
    }

    @Test
    fun `no audio is preferred over dub when no sub exists`() {
        val d = details(listOf(ep("dub", 1, 1, "dub"), ep("none", 1, 1)))
        assertEquals("none", pickEpisode(d, 1, 1)?.data)
    }

    @Test
    fun `the season marker is the number a name ends in`() {
        val names = listOf("Rocky", "Rocky 2", "Rocky II", "Rocky IV", "Rocky Season 12", "Rocky 2nd Season", "Rocky Part 3", "Rocky Season 99999999999")
        assertEquals(listOf(null, 2, 2, 4, 12, 2, 3, null), names.map(::seasonMarker))
    }

    @Test
    fun `anime single season picks by episode number`() {
        val d = details(listOf(ep("a", 1, 1), ep("b", 1, 2), ep("c", 1, 3)))
        assertEquals("b", pickAnimeEpisode(d, "Cowboy Bebop", null, 2)?.data)
    }

    @Test
    fun `anime entry name season marker selects the season`() {
        val d = details(listOf(ep("s1e5", 1, 5), ep("s2e5", 2, 5)))
        assertEquals("s2e5", pickAnimeEpisode(d, "Cowboy Bebop Season 2", null, 5)?.data)
    }

    @Test
    fun `anime no marker uses the first season`() {
        val d = details(listOf(ep("s1e1", 1, 1), ep("s2e1", 2, 1)))
        assertEquals("s1e1", pickAnimeEpisode(d, "Cowboy Bebop", null, 1)?.data)
    }

    @Test
    fun `anime absolute numbering when the first season has no such episode`() {
        val d = details(listOf(ep("s1e1", 1, 1), ep("s2e2", 2, 2), ep("s2e3", 2, 3)))
        assertEquals("s2e3", pickAnimeEpisode(d, "Cowboy Bebop", null, 3)?.data)
    }

    @Test
    fun `anime sub audio is preferred`() {
        val d = details(listOf(ep("dub", 1, 2, "dub"), ep("sub", 1, 2, "sub")))
        assertEquals("sub", pickAnimeEpisode(d, "Cowboy Bebop", null, 2)?.data)
    }

    @Test
    fun `anime matched result season marker selects its season`() {
        val d = details(listOf(ep("s1e5", 1, 5), ep("s2e5", 2, 5)))
        assertEquals("s2e5", pickAnimeEpisode(d, "Cowboy Bebop", "Cowboy Bebop Season 2", 5)?.data)
    }

    @Test
    fun `anime specials with season zero are ignored`() {
        val d = details(listOf(ep("special", 0, 1), ep("e1", 1, 1)))
        assertEquals("e1", pickAnimeEpisode(d, "Cowboy Bebop", null, 1)?.data)
    }

    @Test
    fun `anime episodes without season numbers are found`() {
        val d = details(listOf(ep("e1", null, 1), ep("e2", null, 2)))
        assertEquals("e2", pickAnimeEpisode(d, "Cowboy Bebop", null, 2)?.data)
    }

    @Test
    fun `anime absolute numbering counts an episode once, however many versions it has`() {
        val d = details(listOf(ep("s1e1-dub", 1, 1, "dub"), ep("s1e1-sub", 1, 1, "sub"), ep("s2e1", 2, 1), ep("s2e2", 2, 2)))
        assertEquals("s2e2", pickAnimeEpisode(d, "Cowboy Bebop", null, 3)?.data)
    }

    @Test
    fun `an entry per episode is found, typed as a movie`() {
        val info = TitleInfo(listOf("Fallout"), 2024)
        val results = listOf(result("The Fallout"), result("Fallout S02E04"), result("Fallout S01E04"), result("Mission: Impossible - Fallout *2018*"))
        val m = pickSeriesEntry(info, results, 1, 4)
        assertEquals("Fallout S01E04", m?.name)
        assertEquals(EntryKind.EPISODE, m?.kind)
        assertNull(pickSeriesEntry(info, results, 1, 5))
        assertTrue(listsEpisodes(info, results))
    }

    @Test
    fun `an entry per season is found, other titles with the same words are not`() {
        val info = TitleInfo(listOf("Fallout"), 2024)
        val results = listOf(result("Fallout - Staffel 2"), result("Fallout - Staffel 1"), result("Fallout 4 - Staffel 1"))
        val m = pickSeriesEntry(info, results, 1, 3)
        assertEquals("Fallout - Staffel 1", m?.name)
        assertEquals(EntryKind.SEASON, m?.kind)
        assertNull(pickSeriesEntry(info, results, 3, 1))
    }

    @Test
    fun `the episode of a season entry may carry no season number`() {
        val d = details(listOf(ep("e1", null, 1), ep("e2", null, 2)))
        assertEquals("e2", pickSeasonEntryEpisode(d, 2, 2)?.data)
        assertNull(pickSeasonEntryEpisode(d, 2, 9))
    }
}
