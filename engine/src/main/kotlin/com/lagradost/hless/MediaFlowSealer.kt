package com.lagradost.hless

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Turns the server's plain MediaFlow URLs (`…/proxy/stream?d=…&api_password=…&h_…`)
 * into MediaFlow's encrypted, expiring ones (`POST /generate_url`), so the
 * password never reaches a player. Only for the server's own MediaFlow: an
 * address a person put in their link is never contacted.
 *
 * When sealing fails, a shared server ([shared]) hands the link over without the
 * proxy (the password must not leak to strangers); a private one keeps the plain URL.
 */
class MediaFlowSealer(
    private val base: String,
    private val password: String,
    private val shared: Boolean,
    private val post: suspend (url: String, json: String) -> String? = ::httpPost,
) {
    private class Entry(val url: String, val at: Long)

    // The links come from MediaFlow.wrap, which builds them with OkHttp: compare parsed URLs,
    // not strings, or a base written differently (upper case, :443) would never match.
    private val baseUrl: HttpUrl? = base.toHttpUrlOrNull()
    private val basePath: String = baseUrl?.encodedPath?.trimEnd('/').orEmpty()

    private val cache = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>): Boolean = size > MAX_ENTRIES
    }

    /**
     * Every stream that goes through this MediaFlow, sealed; the others as they are. A stream
     * that cannot play without the proxy may be left out.
     */
    suspend fun sealAll(streams: List<StremioStream>): List<StremioStream> = coroutineScope {
        streams.map { stream ->
            async {
                val url = stream.url
                if (url == null || !carriesPassword(url)) return@async stream
                val sealed = withTimeoutOrNull(BUDGET_MS) { seal(url) }
                when {
                    sealed != null -> stream.copy(url = sealed)
                    shared -> unproxied(stream, url)
                    else -> stream
                }
            }
        }.awaitAll().filterNotNull()
    }

    /** True for any link that would hand this MediaFlow's password to the player, whatever its spelling. */
    private fun carriesPassword(url: String): Boolean =
        url.toHttpUrlOrNull()?.queryParameterValues("api_password")?.contains(password) == true

    /** The MediaFlow endpoint (`/proxy/…`) of a link to this MediaFlow, or null when it points elsewhere. */
    private fun endpointOf(url: HttpUrl): String? {
        val b = baseUrl ?: return null
        if (url.scheme != b.scheme || url.host != b.host || url.port != b.port) return null
        val path = url.encodedPath
        if (!path.startsWith("$basePath/proxy/")) return null
        return path.removePrefix(basePath)
    }

    /** The sealed URL for one plain MediaFlow URL, or null when MediaFlow did not make one. */
    internal suspend fun seal(plain: String): String? {
        val now = System.currentTimeMillis()
        synchronized(cache) { cache[plain] }?.let { if (now - it.at < EXPIRATION_S * 1_000 / 2) return it.url }
        val parsed = plain.toHttpUrlOrNull() ?: return null
        val destination = parsed.queryParameter("d") ?: return null
        val endpoint = endpointOf(parsed) ?: return null
        val body = buildJsonObject {
            put("mediaflow_proxy_url", base)
            put("endpoint", endpoint)
            put("destination_url", destination)
            put("expiration", EXPIRATION_S)
            put("api_password", password)
            put("request_headers", buildJsonObject {
                for (name in parsed.queryParameterNames) {
                    if (name.startsWith("h_")) put(name.removePrefix("h_"), parsed.queryParameter(name).orEmpty())
                }
            })
            put("query_params", buildJsonObject {
                for (name in parsed.queryParameterNames) {
                    if (name != "d" && name != "api_password" && !name.startsWith("h_")) put(name, parsed.queryParameter(name).orEmpty())
                }
            })
        }
        val answer = runCatching { post("$base/generate_url", body.toString()) }.getOrNull() ?: return null
        val url = (runCatching { Json.parseToJsonElement(answer) }.getOrNull() as? JsonObject)?.text("url")
        if (url == null || !url.startsWith("http://") && !url.startsWith("https://") || "api_password=" in url) {
            RateLimitedLog.log("mediaflow-seal", "hless: MediaFlow did not make an encrypted URL (is /generate_url there?)", 600_000L)
            return null
        }
        synchronized(cache) { cache[plain] = Entry(url, now) }
        return url
    }

    /** The stream without the proxy: the player fetches the link itself, with its headers. */
    private fun unproxied(stream: StremioStream, plain: String): StremioStream? {
        val parsed = plain.toHttpUrlOrNull() ?: return stream
        val destination = parsed.queryParameter("d") ?: return stream
        // DRM needs the proxy; without it the stream cannot play.
        if (parsed.queryParameter("key") != null) return null
        val headers = parsed.queryParameterNames.filter { it.startsWith("h_") }
            .associate { it.removePrefix("h_") to parsed.queryParameter(it).orEmpty() }
        val hints = stream.behaviorHints ?: StreamHints()
        return stream.copy(
            url = destination,
            behaviorHints = if (headers.isEmpty() && destination.startsWith("https://")) hints
            else hints.copy(notWebReady = true, proxyHeaders = ProxyHeaders(headers)),
        )
    }

    companion object {
        /** What an answer may lose to a MediaFlow that hangs. Not OkHttp's timeout, which starts only when the call leaves the queue. */
        private const val BUDGET_MS = 3_000L
        private const val EXPIRATION_S = 12 * 3600L
        private const val MAX_ENTRIES = 2_000
        private val client = OkHttpClient.Builder()
            // A whole list is sealed at once.
            .dispatcher(dispatcher(total = 64, perHost = 64))
            .build()
        private val JSON = "application/json".toMediaType()

        private suspend fun httpPost(url: String, json: String): String? =
            client.newCall(Request.Builder().url(url).post(json.toRequestBody(JSON)).build())
                .await { if (it.code == 200) it.body.string() else null }

        /** The sealer for the server's MediaFlow, or null when there is none or sealing is off. */
        fun fromConfig(): MediaFlowSealer? {
            if (!Config.mediaflowEncrypt) return null
            val base = Config.mediaflowUrl ?: return null
            val password = Config.mediaflowPassword ?: return null
            return MediaFlowSealer(base, password, Config.shared)
        }
    }
}
