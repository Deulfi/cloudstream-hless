package com.lagradost.hless

import okhttp3.Request

/** Stremio's own title service: one name, in English, and the year. */
object Cinemeta {
    private val YEAR = Regex("""\d{4}""")

    suspend fun lookup(type: String, imdb: String): TitleInfo? {
        val request = Request.Builder().url("https://v3-cinemeta.strem.io/meta/$type/$imdb.json").build()
        val meta = fetchJson(request)?.obj("meta") ?: return null
        val name = meta.text("name") ?: return null
        // Both are "1999" for a film and "2011–2019" or "2022–" for a series.
        val year = listOfNotNull(meta.text("year"), meta.text("releaseInfo"))
            .firstNotNullOfOrNull { YEAR.find(it)?.value?.toInt() }
        return TitleInfo(listOf(name), year)
    }
}
