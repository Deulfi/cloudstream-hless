package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.SearchResultDto
import kotlinx.coroutines.CancellationException
import java.util.Locale

/** After a failed search that took this long, the second name is not tried: the site is blocked or down. */
private const val SLOW_SEARCH_MS = 3_000L

/** The limit for one search or one details page. */
private const val CALL_TIMEOUT_MS = 20_000L

private const val NO_DATA = "provider_no_data"

/** Of films with the same name, the pages of so many are opened to find the one of the right year. */
private const val MAX_NAMESAKES = 3

/**
 * What a search came to: the entry of the title, or several films of its name. Without any,
 * [wholeSeries] says whether that goes for all episodes.
 */
private class SearchAnswer(val entries: List<EntryMatch>, val wholeSeries: Boolean = false)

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
    /** Called before the first search, to wait for a search place: that wait is no sign of a slow site. */
    awaitTurn: suspend () -> Unit = {},
    /** How many of the names are searched: each language has one, and there is the original or English one. */
    maxNames: Int = maxOf(2, Config.langs.size),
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
    val answer = if (cached != null) SearchAnswer(listOf(cached)) else {
        awaitTurn()
        search(client, providerId, type, id, info, maxNames)
    }
    onOutcome(if (answer.entries.isNotEmpty()) SearchOutcome.HIT else SearchOutcome.MISS)

    var failure: Exception? = null
    for (entry in answer.entries) {
        val details = try {
            client.details(providerId, entry.url, CALL_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Whatever went wrong, the site may have moved: the next request searches again.
            cache.forget(key(entry.kind), providerId)
            // Another film of the same name may still be the right one.
            if (failure == null) failure = e
            continue
        }
        // Many sites give the year only on the title's own page. The rule is pickMatches': two or
        // more years off is another film (a 2019 talk called "Matrix"). Not for series, where
        // sites often give a season's year.
        val anotherFilm = type == "movie" && !id.isKitsu && isAnotherYear(details.year, info.year)
        if (!anotherFilm) {
            if (cached == null) cache.store(key(entry.kind), providerId, entry.url)
            return pickData(details, entry, id, info)
        }
    }
    // Not remembered as missing: the page that failed may have been the right one.
    failure?.let { if (it is EngineException && (it.status == 404 || it.code == NO_DATA)) return null else throw it }
    // Not listed, or only as other films of the same name.
    cache.store(key(if (id.season == null || answer.wholeSeries) EntryKind.SERIES else EntryKind.EPISODE), providerId, null)
    return null
}

/** Searches for at most the first [maxNames] names. */
private suspend fun search(
    client: EngineClient,
    providerId: String,
    type: String,
    id: StremioId,
    info: TitleInfo,
    maxNames: Int,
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
    // A film's year is checked on its page, a series' is not: "The Outsiders" is not "The Outsider".
    val nearNeedsYear = type == "series" && !id.isKitsu
    val seen = mutableListOf<SearchResultDto>()
    for (name in info.names.take(maxNames)) {
        val results = ask(name)
        val entries = pickMatches(info, wanted, results, nearNeedsYear).distinctBy { it.url }.take(MAX_NAMESAKES)
            .map { EntryMatch(it.url, EntryKind.SERIES, it.name) }
            .ifEmpty { listOfNotNull(part(results)) }
        if (entries.isNotEmpty()) return SearchAnswer(entries)
        seen += results
    }
    if (id.season != null && listsEpisodes(info, seen)) {
        // The site lists episodes one by one and the list was cut short: ask for this one.
        // The name is not part of the format string: a "%" in a title would break it.
        val name = info.names.first() + String.format(Locale.ROOT, " S%02dE%02d", id.season, id.episode)
        part(ask(name))?.let { return SearchAnswer(listOf(it)) }
    }
    // "No data" is what an extension with no results often says: a miss, though not a sure one.
    failure?.let { if (it.code != NO_DATA) throw it }
    // Not one entry of this series, and the search worked: no other episode is there either.
    return SearchAnswer(emptyList(), wholeSeries = failure == null && !listsParts(info, seen))
}

private fun pickData(details: DetailsDto, entry: EntryMatch, id: StremioId, info: TitleInfo): String? = when {
    // Some sites hand a film over as its only episode (Kinoger).
    id.episode == null -> details.movieData ?: details.episodes.singleOrNull()?.data
    id.season == null -> pickAnimeEpisode(details, info.names.first(), entry.name, id.episode)?.data
    entry.kind == EntryKind.SERIES -> pickEpisode(details, id.season, id.episode)?.data
    entry.kind == EntryKind.SEASON -> pickSeasonEntryEpisode(details, id.season, id.episode)?.data
    else -> details.movieData ?: pickEpisode(details, id.season, id.episode)?.data
}
