package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.SearchResultDto
import java.util.Locale

/** After a failed search that took this long, the second name is not tried: the site is blocked or down. */
private const val SLOW_SEARCH_MS = 3_000L

/** The limit for one search or one details page. */
private const val CALL_TIMEOUT_MS = 20_000L

private const val NO_DATA = "provider_no_data"

/** What a search came to. Without an [entry], [wholeSeries] says whether that goes for all its episodes. */
private class SearchAnswer(val entry: EntryMatch?, val wholeSeries: Boolean = false)

/**
 * Finds a title at one provider and returns what its `/links` takes, or null when the provider does
 * not have it. The address of the title's page is remembered, and so is that there is none, but not
 * a failed search.
 */
suspend fun resolveData(
    client: EngineClient,
    providerId: String,
    type: String,
    id: StremioId,
    info: TitleInfo,
    cache: MatchCache,
    /** Told once how the search came out, for the provider statistics. */
    onOutcome: (SearchOutcome) -> Unit = {},
): String? {
    fun key(kind: EntryKind) = when (kind) {
        EntryKind.SERIES -> id.title
        EntryKind.SEASON -> "${id.title}:S${id.season}"
        EntryKind.EPISODE -> "${id.title}:S${id.season}E${id.episode}"
    }
    val known = if (id.season == null) {
        listOf(EntryKind.SERIES to cache.lookup(id.title, providerId))
    } else {
        listOf(
            // Only a search that was sure writes a miss for a whole series, so it lasts longer.
            EntryKind.SERIES to cache.lookup(id.title, providerId, MatchCache.SERIES_MISS_TTL_MS),
            EntryKind.SEASON to cache.lookup(key(EntryKind.SEASON), providerId),
            EntryKind.EPISODE to cache.lookup(key(EntryKind.EPISODE), providerId),
        )
    }
    // A known page of the season or episode counts for more than a miss for the whole series.
    val cached = known.firstNotNullOfOrNull { (kind, found) -> (found as? MatchCache.Entry.Hit)?.let { EntryMatch(it.url, kind) } }
    if (cached == null && known.any { (_, found) -> found == MatchCache.Entry.Miss }) return null
    val entry = cached ?: search(client, providerId, type, id, info).let { answer ->
        val kind = answer.entry?.kind ?: if (id.season == null || answer.wholeSeries) EntryKind.SERIES else EntryKind.EPISODE
        cache.store(key(kind), providerId, answer.entry?.url)
        answer.entry
    }
    onOutcome(if (entry != null) SearchOutcome.HIT else SearchOutcome.MISS)
    if (entry == null) return null

    val details = try {
        client.details(providerId, entry.url, CALL_TIMEOUT_MS)
    } catch (e: EngineException) {
        if (e.status != 404 && e.code != NO_DATA) throw e
        cache.forget(key(entry.kind), providerId)
        return null
    }
    // Many sites give the year only on the title's own page. The rule is pickMatch's: two or
    // more years off is another film (a 2019 talk called "Matrix"). Not for series, where
    // sites often give a season's year.
    if (type == "movie" && !id.isKitsu && isAnotherYear(details.year, info.year)) {
        cache.store(id.title, providerId, null)
        return null
    }
    return pickData(details, entry, id, info)
}

/** Searches for at most the first two names. */
private suspend fun search(
    client: EngineClient,
    providerId: String,
    type: String,
    id: StremioId,
    info: TitleInfo,
): SearchAnswer {
    val started = System.nanoTime()
    var failure: ProviderSearchException? = null
    suspend fun ask(query: String): List<SearchResultDto> = try {
        client.search(providerId, query, CALL_TIMEOUT_MS)
    } catch (e: ProviderSearchException) {
        // Some extensions fail when there is simply nothing to list, so a quick failure does not end it.
        if ((System.nanoTime() - started) / 1_000_000 >= SLOW_SEARCH_MS) throw e
        // Two names: the failure that says more wins over "no data".
        if (failure == null || failure?.code == NO_DATA) failure = e
        emptyList()
    }
    fun part(results: List<SearchResultDto>): EntryMatch? =
        if (id.season == null || id.episode == null) null else pickSeriesEntry(info, results, id.season, id.episode)

    val wanted = if (id.isKitsu) wantedKitsuTypes(id.episode) else wantedTypes(type)
    val seen = mutableListOf<SearchResultDto>()
    for (name in info.names.take(2)) {
        val results = ask(name)
        val match = pickMatch(info, wanted, results)?.let { EntryMatch(it.url, EntryKind.SERIES, it.name) } ?: part(results)
        if (match != null) return SearchAnswer(match)
        seen += results
    }
    if (id.season != null && listsEpisodes(info, seen)) {
        // The site lists episodes one by one and the list was cut short: ask for this one.
        // The name is not part of the format string: a "%" in a title would break it.
        val name = info.names.first() + String.format(Locale.ROOT, " S%02dE%02d", id.season, id.episode)
        part(ask(name))?.let { return SearchAnswer(it) }
    }
    // "No data" is what an extension with no results often says: a miss, though not a sure one.
    failure?.let { if (it.code != NO_DATA) throw it }
    // Not one entry of this series, and the search worked: no other episode is there either.
    return SearchAnswer(null, wholeSeries = failure == null && !listsParts(info, seen))
}

private fun pickData(details: DetailsDto, entry: EntryMatch, id: StremioId, info: TitleInfo): String? = when {
    // Some sites hand a film over as its only episode (Kinoger).
    id.episode == null -> details.movieData ?: details.episodes.singleOrNull()?.data
    id.season == null -> pickAnimeEpisode(details, info.names.first(), entry.name, id.episode)?.data
    entry.kind == EntryKind.SERIES -> pickEpisode(details, id.season, id.episode)?.data
    entry.kind == EntryKind.SEASON -> pickSeasonEntryEpisode(details, id.season, id.episode)?.data
    else -> details.movieData ?: pickEpisode(details, id.season, id.episode)?.data
}
