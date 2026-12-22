package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.ExtensionSettingsUpdateDto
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
    /** Whether the engine answers and has loaded its extensions. */
    suspend fun isReady(): Boolean

    suspend fun providers(): List<ProviderInfoDto>

    /** An empty list means the site does not have it; a search that failed throws [ProviderSearchException]. */
    suspend fun search(providerId: String, query: String, timeoutMs: Long): List<SearchResultDto>

    suspend fun details(providerId: String, url: String, timeoutMs: Long): DetailsDto

    /** One page of the provider's main shelves. */
    suspend fun home(providerId: String, page: Int): HomePageDto

    suspend fun links(providerId: String, data: String): LinksResponseDto

    /**
     * [links], telling each link and subtitle the moment its hoster is done (from any thread, but
     * one at a time).
     */
    suspend fun linksAsFound(
        providerId: String,
        data: String,
        onSubtitle: (SubtitleDto) -> Unit,
        onLink: (StreamLinkDto) -> Unit,
    )

    suspend fun syncRepo(url: String): RepositoryDto

    /** Allows installs from this repository. */
    suspend fun consent(url: String)

    suspend fun repoPlugins(url: String): List<RepoPluginDto>

    suspend fun install(repoUrl: String, internalName: String)

    suspend fun plugins(): List<PluginDto>

    /** With it off, as the engine ships, a repository sync never applies an extension's fix. */
    suspend fun setAutoUpdate(enabled: Boolean)

    /** Long-polls for requests that wait for a Cloudflare check to be solved. */
    suspend fun pendingSolves(waitMs: Long): List<SolvePendingDto>

    /** Hands solved cookies back to the engine, with the browser the solver presented. */
    suspend fun completeSolve(taskId: String, targetUrl: String, cookies: String, userAgent: String? = null)
}

/** What the engine may take for one provider's links. */
private const val LINKS_BUDGET_MS = 25_000L

class OkHttpEngineClient(private val baseUrl: String, private val token: String) : EngineClient {
    private val json = Json { ignoreUnknownKeys = true }

    // No read timeout: every call has its own limit, and syncing a repository may well be silent for a minute.
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .dispatcher(dispatcher(total = 256, perHost = 256))
        .build()

    override suspend fun isReady(): Boolean = try {
        get<HealthDto>("/health", 5_000).extensions.phase in setOf("ready", "safe_mode")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    override suspend fun providers(): List<ProviderInfoDto> = get("/providers", 30_000)

    // Not /search: that one answers an empty list for a failure too, and keeps
    // searching after the caller has given up.
    override suspend fun search(providerId: String, query: String, timeoutMs: Long): List<SearchResultDto> =
        parseSearch(exchange("/search/stream", timeoutMs, listOf("q" to query, "plugins" to providerId)) { it.body.string() })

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
        get("/details", timeoutMs, "plugin" to providerId, "url" to url)

    override suspend fun home(providerId: String, page: Int): HomePageDto =
        get("/home", 30_000, "plugin" to providerId, "page" to page.toString())

    override suspend fun links(providerId: String, data: String): LinksResponseDto =
        json.decodeFromString(post("/links", LINKS_TIMEOUT_MS, linksRequest(providerId, data)))

    override suspend fun linksAsFound(
        providerId: String,
        data: String,
        onSubtitle: (SubtitleDto) -> Unit,
        onLink: (StreamLinkDto) -> Unit,
    ) = exchange("/links/stream", LINKS_TIMEOUT_MS, body = linksRequest(providerId, data)) { response ->
        readLinks(generateSequence(response.body.source()::readUtf8Line), onSubtitle, onLink)
    }

    private fun linksRequest(providerId: String, data: String) =
        json.encodeToString(LinksRequestDto(plugin = providerId, data = data, budgetMs = LINKS_BUDGET_MS))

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

    override suspend fun syncRepo(url: String): RepositoryDto =
        json.decodeFromString(post("/repos/sync", 180_000, json.encodeToString(ReposSyncRequestDto(repoUrl = url))))

    override suspend fun consent(url: String) {
        post("/repos/consent", 30_000, json.encodeToString(RepoConsentRequestDto(repoUrl = url, allow = true)))
    }

    override suspend fun repoPlugins(url: String): List<RepoPluginDto> = get("/repos/plugins", 30_000, "repoUrl" to url)

    override suspend fun install(repoUrl: String, internalName: String) {
        post("/plugins/install", 120_000, json.encodeToString(PluginInstallRequestDto(repoUrl = repoUrl, internalName = internalName)))
    }

    override suspend fun plugins(): List<PluginDto> = get("/plugins", 30_000)

    override suspend fun setAutoUpdate(enabled: Boolean) {
        post("/extensions/settings", 30_000, json.encodeToString(ExtensionSettingsUpdateDto(autoUpdate = enabled)))
    }

    override suspend fun pendingSolves(waitMs: Long): List<SolvePendingDto> =
        // The engine holds the request until waitMs elapses.
        get("/solve/pending", waitMs + 10_000, "waitMs" to waitMs.toString())

    override suspend fun completeSolve(taskId: String, targetUrl: String, cookies: String, userAgent: String?) {
        val answer = SolveCallbackRequestDto(taskId = taskId, targetUrl = targetUrl, cookies = cookies, userAgent = userAgent)
        post("/solve-callback", 10_000, json.encodeToString(answer))
    }

    private suspend inline fun <reified T> get(path: String, timeoutMs: Long, vararg query: Pair<String, String>): T =
        json.decodeFromString(exchange(path, timeoutMs, query.asList()) { it.body.string() })

    private suspend fun post(path: String, timeoutMs: Long, body: String): String =
        exchange(path, timeoutMs, body = body) { it.body.string() }

    /** [read] gets a successful response on OkHttp's thread, while it may still be arriving. */
    private suspend fun <T : Any> exchange(
        path: String,
        timeoutMs: Long,
        query: List<Pair<String, String>> = emptyList(),
        body: String? = null,
        read: (Response) -> T,
    ): T {
        val url = "$baseUrl$path".toHttpUrl().newBuilder()
        for ((name, value) in query) url.addQueryParameter(name, value)
        val request = Request.Builder().url(url.build()).header("Authorization", "Bearer $token")
        if (body != null) request.post(body.toRequestBody(JSON))
        var refusals = 0
        while (true) {
            val call = http.newCall(request.build())
            call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            val answer = call.await { response ->
                when {
                    response.isSuccessful -> read(response)
                    // The engine's rate limiter: ask again in a moment, at most 3 times.
                    response.code == 429 && refusals < 3 -> null
                    else -> throw parseError(response.code, response.body.string())
                }
            }
            if (answer != null) return answer
            refusals++
            delay(250)
        }
    }

    internal fun parseError(status: Int, body: String): EngineException {
        val error = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
        // "failure" is null for the engine's own refusals (429, 404, 422).
        val code = error?.obj("failure")?.text("code") ?: error?.text("code")
        return EngineException(status, code, error?.text("error") ?: "engine returned HTTP $status")
    }

    private companion object {
        /** The engine may take the full budget before it answers with a timeout failure. */
        const val LINKS_TIMEOUT_MS = LINKS_BUDGET_MS + 5_000
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
