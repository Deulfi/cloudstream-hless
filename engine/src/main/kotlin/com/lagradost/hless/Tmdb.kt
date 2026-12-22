package com.lagradost.hless

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.util.concurrent.atomic.AtomicBoolean

object Tmdb {
    private val rejected = AtomicBoolean()

    /** True once TMDB refused the key; it is not asked again until a restart. */
    fun isRejected(): Boolean = rejected.get()

    suspend fun lookup(type: String, imdb: String, key: String, langs: List<String>): TitleInfo? {
        val find = get("/find/$imdb", "external_source", "imdb_id", key) ?: return null
        val id = findId(type, find) ?: return null
        val path = if (type == "movie") "/movie/$id" else "/tv/$id"
        val details = get(path, "append_to_response", "translations", key) ?: return null
        return buildNames(type, find, details, langs)
    }

    private suspend fun get(path: String, parameter: String, value: String, key: String): JsonObject? {
        val url = "https://api.themoviedb.org/3$path".toHttpUrl().newBuilder().addQueryParameter(parameter, value)
        val request = Request.Builder()
        // A v4 token is a JWT and goes into a header; a v3 key is a query parameter.
        if (key.startsWith("eyJ")) request.header("Authorization", "Bearer $key") else url.addQueryParameter("api_key", key)
        return fetchJson(request.url(url.build()).build()) { status ->
            if (status == 401 && !rejected.getAndSet(true)) {
                println("hless: TMDB key rejected; falling back to Cinemeta until restart")
            }
        }
    }

    private fun firstResult(type: String, find: JsonObject): JsonObject? =
        (find[if (type == "movie") "movie_results" else "tv_results"] as? JsonArray)?.firstOrNull() as? JsonObject

    /** The TMDB id of a `/find` answer's first result. */
    fun findId(type: String, find: JsonObject): Int? = firstResult(type, find)?.text("id")?.toIntOrNull()

    /**
     * The title from the `/find` answer and its [details]: up to 4 different names, those in the
     * preferred languages first, then the original and the English one.
     */
    fun buildNames(type: String, find: JsonObject, details: JsonObject, langs: List<String>): TitleInfo? {
        val movie = type == "movie"
        val result = firstResult(type, find) ?: return null
        val field = if (movie) "title" else "name"
        val translations = (details.obj("translations")?.get("translations") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val translated = langs.map { lang ->
            translations.firstOrNull { it.text("iso_639_1").equals(lang, ignoreCase = true) }?.obj("data")?.text(field)
        }
        val names = (translated + result.text(if (movie) "original_title" else "original_name") + result.text(field))
            .mapNotNull { it?.ifBlank { null } }
            .distinctBy(::normalize)
            .take(4)
        if (names.isEmpty()) return null
        val date = result.text(if (movie) "release_date" else "first_air_date")
        // A series has no single runtime.
        val runtime = if (movie) details.text("runtime")?.toIntOrNull()?.takeIf { it > 0 } else null
        return TitleInfo(names, date?.take(4)?.toIntOrNull(), runtime)
    }
}
