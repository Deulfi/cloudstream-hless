package com.lagradost.hless

import kotlinx.serialization.json.JsonObject
import okhttp3.Request

object Kitsu {
    /** The entry's `data.attributes`, or null. */
    suspend fun detail(id: String): JsonObject? {
        val request = Request.Builder()
            .url("https://kitsu.io/api/edge/anime/$id")
            .header("Accept", "application/vnd.api+json")
            .build()
        return fetchJson(request)?.obj("data")?.obj("attributes")
    }

    /** The entry's different names, the English one first, and its start year; null when it has no usable name. */
    fun parse(attributes: JsonObject): TitleInfo? {
        val titles = attributes.obj("titles")
        val names = listOfNotNull(titles?.text("en"), titles?.text("en_jp"), attributes.text("canonicalTitle"))
            .filter { normalize(it).isNotEmpty() }
            .distinctBy(::normalize)
        if (names.isEmpty()) return null
        return TitleInfo(names, attributes.text("startDate")?.take(4)?.toIntOrNull())
    }
}

/** Titles by Kitsu id. */
class KitsuLookup(
    private val store: JsonFileStore = HlessStores.kitsuStore,
    private val detail: suspend (String) -> JsonObject? = Kitsu::detail,
) : TitleLookup {

    override suspend fun lookup(type: String, id: String): TitleInfo? {
        val number = id.removePrefix("kitsu:")
        val key = "kitsu|$number"
        return store.read<TitleInfo>(key, TITLE_TTL_MS)
            ?: detail(number)?.let(Kitsu::parse)?.also { store.write(key, it) }
    }
}
