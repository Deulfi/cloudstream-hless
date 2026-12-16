package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.HealthDto
import com.lagradost.macos.models.HomePageDto
import com.lagradost.macos.models.LinksRequestDto
import com.lagradost.macos.models.LinksResponseDto
import com.lagradost.macos.models.LinksStreamEventDto
import com.lagradost.macos.models.PluginDto
import com.lagradost.macos.models.PluginInstallRequestDto
import com.lagradost.macos.models.ProviderInfoDto
import com.lagradost.macos.models.RepoConsentRequestDto
import com.lagradost.macos.models.RepoPluginDto
import com.lagradost.macos.models.ReposSyncRequestDto
import com.lagradost.macos.models.RepositoryDto
import com.lagradost.macos.models.SearchResultDto
import com.lagradost.macos.models.SearchStreamEventDto
import com.lagradost.macos.models.SolveCallbackRequestDto
import com.lagradost.macos.models.SolvePendingDto
import com.lagradost.macos.models.StreamLinkDto
import com.lagradost.macos.models.SubtitleDto
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.concurrent.TimeUnit

/** A non-2xx engine response. [code] comes from the JSON body when present. */
open class EngineException(
    val status: Int,
    val code: String?,
    message: String,
) : Exception(message)

/** The provider's search failed (blocked, down, broken); the engine itself is fine. */
class ProviderSearchException(code: String?, message: String) : EngineException(502, code, message)

/** Typed client for the engine's loopback HTTP API. */
interface EngineClient {
    suspend fun health(): HealthDto

    suspend fun awaitReady(timeoutMs: Long)

    suspend fun providers(timeoutMs: Long = 30_000): List<ProviderInfoDto>

    /** An empty list means the site does not have it; a search that failed throws [ProviderSearchException]. */
    suspend fun search(providerId: String, query: String, timeoutMs: Long): List<SearchResultDto>

    suspend fun details(providerId: String, url: String, timeoutMs: Long): DetailsDto

    /** GET /home — one page of the provider's main shelves. */
    suspend fun home(providerId: String, page: Int, timeoutMs: Long = 30_000): HomePageDto

    /** [budgetMs] is clamped to 1000..45000, the engine's valid range. */
    suspend fun links(providerId: String, data: String, budgetMs: Long): LinksResponseDto

    /**
     * [links], telling each link and subtitle the moment its hoster is done (from any thread, but
     * one at a time). The default tells them all at the end.
     */
    suspend fun linksAsFound(
        providerId: String,
        data: String,
        budgetMs: Long,
        onSubtitle: (SubtitleDto) -> Unit,
        onLink: (StreamLinkDto) -> Unit,
    ) {
        val response = links(providerId, data, budgetMs)
        response.subtitles.forEach(onSubtitle)
        response.links.forEach(onLink)
    }

    suspend fun repos(timeoutMs: Long = 30_000): List<RepositoryDto>

    suspend fun syncRepo(url: String, installAll: Boolean, timeoutMs: Long = 180_000): RepositoryDto

    suspend fun consent(url: String, timeoutMs: Long = 30_000)

    suspend fun repoPlugins(url: String, timeoutMs: Long = 30_000): List<RepoPluginDto>

    suspend fun install(repoUrl: String, internalName: String, timeoutMs: Long = 120_000): PluginDto

    suspend fun plugins(timeoutMs: Long = 30_000): List<PluginDto>

    /** Long-polls parked Cloudflare challenge tasks (GET /solve/pending). */
    /**
     * POST /extensions/settings `{"autoUpdate": enabled}`. The engine ships with it off, and
     * then a repository re-sync never applies an extension's fix. Default: do nothing.
     */
    suspend fun setAutoUpdate(enabled: Boolean) {}

    suspend fun pendingSolves(waitMs: Long): List<SolvePendingDto>

    /** Hands solved cookies back to the engine (POST /solve-callback), with the browser the solver presented. */
    suspend fun completeSolve(taskId: String, targetUrl: String, cookies: String, userAgent: String? = null)
}

class OkHttpEngineClient(
    private val baseUrl: String,
    private val token: String,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .dispatcher(dispatcher(total = 256, perHost = 256))
        .build(),
) : EngineClient {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val base: HttpUrl = baseUrl.toHttpUrl()

    override suspend fun health(): HealthDto =
        request("GET", "/health", auth = false, timeoutMs = 5_000) {
            json.decodeFromString<HealthDto>(it)
        }

    override suspend fun awaitReady(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val health = runCatching { health() }.getOrNull()
            if (health != null) {
                val phase = health.extensions.phase
                if (phase == "ready" || phase == "safe_mode") return
            }
            if (System.currentTimeMillis() >= deadline) {
                throw IllegalStateException("engine not ready after ${timeoutMs} ms")
            }
            delay(500)
        }
    }

    override suspend fun providers(timeoutMs: Long): List<ProviderInfoDto> =
        request("GET", "/providers", timeoutMs = timeoutMs) {
            json.decodeFromString<List<ProviderInfoDto>>(it)
        }

    override suspend fun search(providerId: String, query: String, timeoutMs: Long): List<SearchResultDto> =
        request(
            "GET",
            // Not /search: that one answers an empty list for a failure too, and keeps
            // searching after the caller has given up.
            "/search/stream",
            query = { it.addQueryParameter("q", query).addQueryParameter("plugins", providerId) },
            timeoutMs = timeoutMs,
        ) {
            parseSearch(it)
        }

    /** One JSON event per line, closed by `done`. */
    internal fun parseSearch(text: String): List<SearchResultDto> {
        val events = text.lineSequence().filter { it.isNotBlank() }
            .map { json.decodeFromString<SearchStreamEventDto>(it) }.toList()
        events.firstOrNull { it.type == "provider_error" }?.let {
            throw ProviderSearchException(it.failure?.code, it.error ?: "search failed")
        }
        if (events.none { it.type == "done" }) throw ProviderSearchException(null, "search was cut short")
        return events.flatMap { it.results }
    }

    override suspend fun details(providerId: String, url: String, timeoutMs: Long): DetailsDto =
        request(
            "GET",
            "/details",
            query = { it.addQueryParameter("plugin", providerId).addQueryParameter("url", url) },
            timeoutMs = timeoutMs,
        ) {
            json.decodeFromString<DetailsDto>(it)
        }

    override suspend fun home(providerId: String, page: Int, timeoutMs: Long): HomePageDto =
        request(
            "GET",
            "/home",
            query = { it.addQueryParameter("plugin", providerId).addQueryParameter("page", page.toString()) },
            timeoutMs = timeoutMs,
        ) {
            json.decodeFromString<HomePageDto>(it)
        }

    override suspend fun links(providerId: String, data: String, budgetMs: Long): LinksResponseDto {
        val budget = budgetMs.coerceIn(1_000L, 45_000L)
        val body = json.encodeToString(LinksRequestDto(plugin = providerId, data = data, budgetMs = budget))
        return request(
            "POST",
            "/links",
            body = body,
            // The engine may take the full budget before answering with a timeout failure.
            timeoutMs = budget + 5_000,
        ) {
            json.decodeFromString<LinksResponseDto>(it)
        }
    }

    override suspend fun linksAsFound(
        providerId: String,
        data: String,
        budgetMs: Long,
        onSubtitle: (SubtitleDto) -> Unit,
        onLink: (StreamLinkDto) -> Unit,
    ) {
        val budget = budgetMs.coerceIn(1_000L, 45_000L)
        val body = json.encodeToString(LinksRequestDto(plugin = providerId, data = data, budgetMs = budget))
        exchange("POST", "/links/stream", body = body, timeoutMs = budget + 5_000) { response ->
            readLinks(generateSequence { response.body.source().readUtf8Line() }, onSubtitle, onLink)
        }
    }

    /** One JSON event per line, closed by `done`. Links already told stay valid when it throws. */
    internal fun readLinks(lines: Sequence<String>, onSubtitle: (SubtitleDto) -> Unit, onLink: (StreamLinkDto) -> Unit) {
        for (line in lines) {
            if (line.isBlank()) continue
            val event = json.decodeFromString<LinksStreamEventDto>(line)
            event.subtitle?.let(onSubtitle)
            event.link?.let(onLink)
            if (event.type == "error" || event.type == "done" && event.outcome == "failure") {
                val failure = event.failures.firstOrNull()
                throw EngineException(502, failure?.code, failure?.publicMessage ?: event.error ?: "no links")
            }
            if (event.type == "done") return
        }
        throw EngineException(502, null, "links were cut short")
    }

    override suspend fun repos(timeoutMs: Long): List<RepositoryDto> =
        request("GET", "/repos", timeoutMs = timeoutMs) {
            json.decodeFromString<List<RepositoryDto>>(it)
        }

    override suspend fun syncRepo(url: String, installAll: Boolean, timeoutMs: Long): RepositoryDto =
        request(
            "POST",
            "/repos/sync",
            body = json.encodeToString(
                ReposSyncRequestDto(repoUrl = url, installAll = installAll),
            ),
            timeoutMs = timeoutMs,
        ) {
            json.decodeFromString<RepositoryDto>(it)
        }

    override suspend fun consent(url: String, timeoutMs: Long) {
        request(
            "POST",
            "/repos/consent",
            body = json.encodeToString(RepoConsentRequestDto(repoUrl = url, allow = true)),
            timeoutMs = timeoutMs,
        ) {
        }
    }

    override suspend fun repoPlugins(url: String, timeoutMs: Long): List<RepoPluginDto> =
        request(
            "GET",
            "/repos/plugins",
            query = { it.addQueryParameter("repoUrl", url) },
            timeoutMs = timeoutMs,
        ) {
            json.decodeFromString<List<RepoPluginDto>>(it)
        }

    override suspend fun install(repoUrl: String, internalName: String, timeoutMs: Long): PluginDto =
        request(
            "POST",
            "/plugins/install",
            body = json.encodeToString(
                PluginInstallRequestDto(repoUrl = repoUrl, internalName = internalName),
            ),
            timeoutMs = timeoutMs,
        ) {
            json.decodeFromString<PluginDto>(it)
        }

    override suspend fun plugins(timeoutMs: Long): List<PluginDto> =
        request("GET", "/plugins", timeoutMs = timeoutMs) {
            json.decodeFromString<List<PluginDto>>(it)
        }

    override suspend fun pendingSolves(waitMs: Long): List<SolvePendingDto> =
        request(
            "GET",
            "/solve/pending",
            query = { it.addQueryParameter("waitMs", waitMs.toString()) },
            // The engine holds the request until waitMs elapses.
            timeoutMs = waitMs + 10_000,
        ) {
            json.decodeFromString<List<SolvePendingDto>>(it)
        }

    override suspend fun setAutoUpdate(enabled: Boolean) {
        request(
            "POST",
            "/extensions/settings",
            body = """{"autoUpdate":$enabled}""",
            timeoutMs = 30_000,
        ) {
        }
    }

    override suspend fun completeSolve(taskId: String, targetUrl: String, cookies: String, userAgent: String?) {
        request(
            "POST",
            "/solve-callback",
            body = json.encodeToString(
                SolveCallbackRequestDto(taskId = taskId, targetUrl = targetUrl, cookies = cookies, userAgent = userAgent),
            ),
            timeoutMs = 10_000,
        ) {
        }
    }

    private suspend fun <T> request(
        method: String,
        path: String,
        query: (HttpUrl.Builder) -> Unit = {},
        body: String? = null,
        timeoutMs: Long,
        auth: Boolean = true,
        decode: (String) -> T,
    ): T = decode(exchange(method, path, query, body, timeoutMs, auth) { it.body.string() })

    /** [read] gets a successful response on OkHttp's thread, while it may still be arriving. */
    private suspend fun <T> exchange(
        method: String,
        path: String,
        query: (HttpUrl.Builder) -> Unit = {},
        body: String? = null,
        timeoutMs: Long,
        auth: Boolean = true,
        read: (Response) -> T,
    ): T {
        val url = base.newBuilder()
            .encodedPath(path)
            .apply { query(this) }
            .build()
        val builder = Request.Builder()
            .url(url)
            .method(method, body?.toRequestBody(JSON_MEDIA_TYPE))
        if (auth) builder.header("Authorization", "Bearer $token")
        var retries = 0
        while (true) {
            val call = httpClient.newCall(builder.build())
            call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            // Null: 429, the engine's rate limiter refused; wait and retry, at most 3 times.
            val answer = call.await { response ->
                when {
                    response.isSuccessful -> Answer(read(response))
                    response.code == 429 && retries < 3 -> null
                    else -> throw parseError(response.code, response.body.string())
                }
            }
            if (answer != null) return answer.value
            retries++
            delay(250)
        }
    }

    private class Answer<T>(val value: T)

    internal fun parseError(status: Int, body: String): EngineException {
        val obj = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
        fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull
        // "failure" is null for the engine's own refusals (429, 404, 422).
        val code = (obj?.get("failure") as? JsonObject)?.text("code") ?: obj?.text("code")
        return EngineException(status, code, obj?.text("error") ?: "engine returned HTTP $status")
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()!!
    }
}
