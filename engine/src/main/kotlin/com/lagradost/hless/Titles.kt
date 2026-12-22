package com.lagradost.hless

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The names of a title, most useful first, its year and, for a movie, its runtime in minutes when TMDB knows it. */
@Serializable
data class TitleInfo(val names: List<String>, val year: Int?, val runtimeMin: Int? = null)

interface TitleLookup {
    /** [id] is a [StremioId.title]. */
    suspend fun lookup(type: String, id: String): TitleInfo?
}

/** How long a title's names are kept on disk. */
internal val TITLE_TTL_MS = TimeUnit.DAYS.toMillis(30)

/** Titles by IMDb id, from TMDB or else from Cinemeta. */
class TitleSource(
    private val store: JsonFileStore = HlessStores.titleStore,
    private val tmdbKey: String? = Config.tmdbKey,
    private val langs: List<String> = Config.langs,
    private val tmdb: suspend (String, String, String, List<String>) -> TitleInfo? = Tmdb::lookup,
    private val cinemeta: suspend (String, String) -> TitleInfo? = Cinemeta::lookup,
) : TitleLookup {

    override suspend fun lookup(type: String, id: String): TitleInfo? {
        // v2: entries carry the runtime; older ones have none.
        val key = "v2|$type|$id|${langs.joinToString(",")}"
        store.read<TitleInfo>(key, TITLE_TTL_MS)?.let { return it }
        val askTmdb = tmdbKey != null && !Tmdb.isRejected()
        val info = if (askTmdb) tmdb(type, id, tmdbKey, langs) else null
        if (info != null) {
            store.write(key, info)
            return info
        }
        val fallback = cinemeta(type, id) ?: return null
        // The English-only fallback is kept only when TMDB was not an option. If TMDB
        // was asked and failed, a bad moment must not leave the title without its
        // translated names for a month.
        if (!askTmdb) store.write(key, fallback)
        return fallback
    }
}

private val client = OkHttpClient.Builder()
    .connectTimeout(5, TimeUnit.SECONDS)
    .readTimeout(5, TimeUnit.SECONDS)
    .dispatcher(dispatcher(total = 64, perHost = 64))
    .build()

/** The JSON object a title service answers with; null after an error or when it takes too long. */
internal suspend fun fetchJson(request: Request, onStatus: (Int) -> Unit = {}): JsonObject? = try {
    client.newCall(request).await { response ->
        onStatus(response.code)
        if (response.isSuccessful) Json.parseToJsonElement(response.body.string()) as? JsonObject else null
    }
} catch (e: IOException) {
    null
} catch (e: SerializationException) {
    null
}
