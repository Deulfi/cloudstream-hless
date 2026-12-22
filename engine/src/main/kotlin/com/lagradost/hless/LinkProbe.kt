package com.lagradost.hless

import com.lagradost.macos.models.StreamLinkDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** Learns the facts of one link; null means unknown. Never throws except for cancellation. */
interface Prober {
    suspend fun probe(link: StreamLinkDto): LinkFacts?
}

/**
 * Fetches a link's playlist (HLS) or its headers (direct files) with the
 * link's own request headers and reads the facts out of them.
 *
 * Results are kept in memory only: these URLs are usually signed and
 * short-lived. Facts live 10 minutes, a failed probe 1 minute.
 */
class LinkProbe(
    private val http: ProbeHttp,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxEntries: Int = 500,
    private val timeoutMs: Long = 3_000L,
) : Prober {
    private data class Key(val type: String, val url: String, val headers: Map<String, String>)
    private class Entry(val facts: LinkFacts?, val at: Long)

    private val semaphore = Semaphore(16)
    private val cache = object : LinkedHashMap<Key, Entry>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>): Boolean = size > maxEntries
    }

    override suspend fun probe(link: StreamLinkDto): LinkFacts? {
        if (link.type != "M3U8" && link.type != "VIDEO") return null
        val key = Key(link.type, link.url, link.headers)
        synchronized(cache) { cache[key] }?.let { entry ->
            val ttl = if (entry.facts != null) FACTS_TTL_MS else MISS_TTL_MS
            if (clock() - entry.at < ttl) return entry.facts
        }
        val facts = try {
            semaphore.withPermit { withTimeoutOrNull(timeoutMs) { read(link) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        synchronized(cache) { cache[key] = Entry(facts, clock()) }
        return facts
    }

    private suspend fun read(link: StreamLinkDto): LinkFacts? {
        if (link.type == "M3U8") {
            val response = http.fetch("GET", link.url, link.headers, PLAYLIST_LIMIT) ?: return null
            if (response.status != 200) return unusable(link, "HTTP ${response.status}")
            return parseHls(String(response.body, Charsets.UTF_8)) ?: unusable(link, "not a playlist")
        }
        val head = http.fetch("HEAD", link.url, link.headers, 0)
        head?.fileSize()?.let { return LinkFacts(Kind.FILE, sizeBytes = it) }
        val ranged = http.fetch("GET", link.url, link.headers, 1, range = "bytes=0-0")
        ranged?.fileSize()?.let { return LinkFacts(Kind.FILE, sizeBytes = it) }
        return unusable(link, "no size (HEAD ${head?.status}, range ${ranged?.status})")
    }

    private fun ProbeResponse.fileSize() = parseFileHeaders(status, headers["content-length"], headers["content-range"])

    /** Says once in a while which host gave nothing usable and why; host and status only, never the URL. */
    private fun unusable(link: StreamLinkDto, why: String): LinkFacts? {
        val host = hostOf(link.url)
        RateLimitedLog.log("probe-unusable:$host", "hless: probe found nothing host=$host: $why")
        return null
    }

    private companion object {
        const val PLAYLIST_LIMIT = 512 * 1024
        const val FACTS_TTL_MS = 10 * 60_000L
        const val MISS_TTL_MS = 60_000L
    }
}
