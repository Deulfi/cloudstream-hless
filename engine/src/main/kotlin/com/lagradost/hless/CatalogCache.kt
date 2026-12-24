package com.lagradost.hless

import com.lagradost.macos.models.SearchResultDto
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/**
 * One scrape of a provider's home page (or one catalog search) for everybody who asks:
 * the movie and the series catalog of a provider are the same page. Stremio asks for all
 * catalogs at once, so only a few are fetched at a time. Failures and empty pages are not kept.
 */
internal class CatalogCache(private val client: EngineClient) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val entries = ConcurrentHashMap<String, CompletableDeferred<List<SearchResultDto>>>()
    private val gate = Semaphore(CONCURRENCY)

    /**
     * The first home page that goes on after the [shown] titles of [types] the app has already: it
     * counts titles, and a page of a site can have any number. What an earlier page had is left
     * out, and a page without anything new is the end: many sites send the same one for ever.
     */
    suspend fun homeAfter(providerId: String, types: Set<String>, shown: Int): List<SearchResultDto> {
        val seen = HashSet<String>()
        for (page in 1..MAX_PAGES) {
            val fresh = home(providerId, page).filter { it.type in types && seen.add(it.url) }
            if (fresh.isEmpty() || seen.size > shown) return fresh
        }
        return emptyList()
    }

    private suspend fun home(providerId: String, page: Int): List<SearchResultDto> =
        shared("home|$page|$providerId", HOME_TTL_MS) {
            client.home(providerId, page).lists.flatMap { it.items }
        }

    suspend fun search(providerId: String, query: String): List<SearchResultDto> =
        shared("search|$providerId|$query", SEARCH_TTL_MS) {
            try {
                client.search(providerId, query, timeoutMs = 30_000)
            } catch (e: ProviderSearchException) {
                emptyList()   // one broken site is an empty row in Stremio's search, not an error
            }
        }

    private suspend fun shared(key: String, ttlMs: Long, load: suspend () -> List<SearchResultDto>): List<SearchResultDto> {
        val mine = CompletableDeferred<List<SearchResultDto>>()
        entries.putIfAbsent(key, mine)?.let { return it.await() }
        // In its own scope: a person who leaves must not cancel the page for the others.
        scope.launch {
            try {
                val items = gate.withPermit { load() }
                mine.complete(items)
                if (items.isNotEmpty() && entries.size <= MAX_ENTRIES) delay(ttlMs)
            } catch (e: Throwable) {
                mine.completeExceptionally(e)
            } finally {
                entries.remove(key, mine)
            }
        }
        return mine.await()
    }

    companion object {
        const val HOME_TTL_MS = 10 * 60_000L
        private const val SEARCH_TTL_MS = 60_000L
        private const val CONCURRENCY = 8
        private const val MAX_PAGES = 100
        /** With 100 providers: the first page of each, a search at each, and room for scrolling. */
        private const val MAX_ENTRIES = 300
    }
}
