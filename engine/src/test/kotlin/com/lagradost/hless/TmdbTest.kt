package com.lagradost.hless

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TmdbTest {
    private fun parse(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `find id comes from the first movie result`() {
        val find = parse("""{"movie_results":[{"id":27205,"title":"Inception"}],"tv_results":[]}""")
        assertEquals(27205, Tmdb.findId("movie", find))
    }

    @Test
    fun `find id comes from the first tv result`() {
        val find = parse("""{"movie_results":[],"tv_results":[{"id":1396,"name":"Breaking Bad"}]}""")
        assertEquals(1396, Tmdb.findId("series", find))
    }

    @Test
    fun `empty find results give no id`() {
        val find = parse("""{"movie_results":[],"tv_results":[]}""")
        assertNull(Tmdb.findId("movie", find))
        assertNull(Tmdb.findId("series", find))
    }

    @Test
    fun `names are preferred language first then original then english`() {
        val find = parse(
            """{"movie_results":[{"id":191037,"title":"The Great Beauty","original_title":"La Grande Bellezza","release_date":"2013-10-15"}]}""",
        )
        val translations = parse(
            """{"translations":{"translations":[
                {"iso_639_1":"de","data":{"title":"Die große Schönheit"}},
                {"iso_639_1":"en","data":{"title":"The Great Beauty"}}
            ]}}""",
        )
        val info = Tmdb.buildNames("movie", find, translations, listOf("de", "en"))
        assertEquals(listOf("Die große Schönheit", "The Great Beauty", "La Grande Bellezza"), info?.names)
        assertEquals(2013, info?.year)
    }

    @Test
    fun `series uses name and first air date`() {
        val find = parse(
            """{"tv_results":[{"id":1396,"name":"Breaking Bad","original_name":"Breaking Bad","first_air_date":"2008-01-20"}]}""",
        )
        val translations = parse("""{"translations":{"translations":[]}}""")
        val info = Tmdb.buildNames("series", find, translations, listOf("en"))
        assertEquals(listOf("Breaking Bad"), info?.names)
        assertEquals(2008, info?.year)
    }

    @Test
    fun `empty movie results give no names`() {
        val find = parse("""{"movie_results":[]}""")
        val translations = parse("""{"translations":{"translations":[]}}""")
        assertNull(Tmdb.buildNames("movie", find, translations, listOf("en")))
    }

    @Test
    fun `appended nested translations are read`() {
        val find = parse(
            """{"movie_results":[{"id":603,"title":"The Matrix","original_title":"The Matrix","release_date":"1999-03-30"}]}""",
        )
        val appended = parse(
            """{"adult":false,"translations":{"translations":[
                {"iso_639_1":"de","data":{"title":"Matrix"}},
                {"iso_639_1":"en","data":{"title":""}}
            ]}}""",
        )
        val info = Tmdb.buildNames("movie", find, appended, listOf("de", "en"))
        assertEquals(listOf("Matrix", "The Matrix"), info?.names)
        assertEquals(1999, info?.year)
    }

    @Test
    fun `a movie's runtime is read from the detail response, zero and series give none`() {
        val movie = parse(
            """{"movie_results":[{"id":1,"title":"A","original_title":"A","release_date":"2026-07-29"}]}""",
        )
        assertEquals(150, Tmdb.buildNames("movie", movie, parse("""{"runtime":150,"translations":{"translations":[]}}"""), listOf("en"))?.runtimeMin)
        assertNull(Tmdb.buildNames("movie", movie, parse("""{"runtime":0,"translations":{"translations":[]}}"""), listOf("en"))?.runtimeMin)
        assertNull(Tmdb.buildNames("movie", movie, parse("""{"translations":{"translations":[]}}"""), listOf("en"))?.runtimeMin)
        val series = parse("""{"tv_results":[{"id":2,"name":"S","original_name":"S","first_air_date":"2020-01-01"}]}""")
        assertNull(Tmdb.buildNames("series", series, parse("""{"runtime":45,"translations":{"translations":[]}}"""), listOf("en"))?.runtimeMin)
    }

    @Test
    fun `a null in the answer is not a name`() {
        val find = parse("""{"movie_results":[{"id":1,"title":null,"original_title":"A","release_date":null}]}""")
        assertEquals(TitleInfo(listOf("A"), null), Tmdb.buildNames("movie", find, parse("{}"), listOf("en")))
    }
}
