package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.SearchResultDto

private val defaultCache = MatchCache(HlessStores.matchStore)

/** After a failed search that took this long, the second name is not tried: the site is blocked or down. */
private const val SLOW_SEARCH_MS = 3_000L

private const val NO_DATA = "provider_no_data"

/**
 * Resolves the /links data string for one (provider, title), 2d step 3:
 * search (at most the first two names) -> pickMatch -> cache -> details ->
 * movieData or episode.data.
 *
 * For a Kitsu id (3d) the wanted types come from [wantedKitsuTypes], the
 * cache key is `kitsu:<id>`, and the details pick is
 * [pickAnimeEpisode] (or the only episode, when the provider models films
 * as one episode).
 *
 * A film whose details page gives another year is a miss, too.
 *
 * A series that the site does not list at all is remembered for every episode.
 *
 * Failed searches are not stored as misses; a details 404 / provider_no_data
 * forgets the cached url.
 */
suspend fun resolveData(
    client: EngineClient,
    providerId: String,
    type: String,
    id: StremioId,
    info: TitleInfo,
    timeoutMs: Long,
    cache: MatchCache = defaultCache,
    /** Told once how the search came out, for the provider statistics. */
    onOutcome: (SearchOutcome) -> Unit = {},
): String? {
    val key = id.imdb ?: id.kitsu?.let { "kitsu:$it" } ?: return null
    val kitsu = id.kitsu != null
    // Providers list a series as one entry, one per season ("Fallout - Staffel 1") or one per
    // episode ("Fallout S01E04"); those two are remembered per season and per episode.
    val season = id.season
    val episode = id.episode
    val perEntry = !kitsu && type == "series" && season != null && episode != null
    val seasonKey = "$key:S$season"
    val episodeKey = "$key:S${season}E$episode"
    var kind = EntryKind.SERIES
    var matchName: String? = null
    // Misses for the whole series are written only by a search that was sure (see below), so they last longer.
    var cached: MatchCache.Entry =
        if (perEntry) cache.lookup(key, providerId, MatchCache.SERIES_MISS_TTL) else cache.lookup(key, providerId)
    if (perEntry) {
        // A known page of the season or episode counts for more than a series-wide miss.
        if (cached !is MatchCache.Entry.Hit) {
            val s1 = cache.lookup(seasonKey, providerId)
            if (s1 is MatchCache.Entry.Hit) { cached = s1; kind = EntryKind.SEASON }
        }
        if (cached !is MatchCache.Entry.Hit) {
            val e1 = cache.lookup(episodeKey, providerId)
            if (e1 is MatchCache.Entry.Hit) { cached = e1; kind = EntryKind.EPISODE }
            else if (cached is MatchCache.Entry.Absent) cached = e1
        }
    }
    val url: String? = when (val hit = cached) {
        is MatchCache.Entry.Absent -> {
            val searchStarted = System.nanoTime()
            var match: SearchResultDto? = null
            var sawEpisodes = false
            var sawTitle = false
            var failure: ProviderSearchException? = null
            /** Null when the search failed. */
            suspend fun search(query: String): List<SearchResultDto>? = try {
                client.search(providerId, query, timeoutMs)
            } catch (e: ProviderSearchException) {
                // Some extensions fail when there is simply nothing to list, so a quick failure does not end it.
                if ((System.nanoTime() - searchStarted) / 1_000_000 >= SLOW_SEARCH_MS) throw e
                // Two names: the failure that says more wins over "no data".
                if (failure == null || failure?.code == NO_DATA) failure = e
                null
            }
            for (name in info.names.take(2)) {
                val results = search(name) ?: continue
                val plain = pickMatch(info, type, results, kitsu, id.episode)
                if (plain != null) {
                    match = plain
                    break
                }
                if (perEntry) {
                    pickSeriesEntry(info, results, season!!, episode!!)?.let {
                        match = it.result
                        kind = it.kind
                    }
                    if (match != null) break
                    sawEpisodes = sawEpisodes || listsEpisodes(info, results)
                    sawTitle = sawTitle || listsParts(info, results)
                }
            }
            if (match == null && perEntry && sawEpisodes) {
                // The site lists episodes one by one and the list was cut short: ask for this one.
                val results = search(
                    // The name is not part of the format string: a "%" in a title would break it.
                    info.names.first() + String.format(java.util.Locale.ROOT, " S%02dE%02d", season, episode),
                ).orEmpty()
                pickSeriesEntry(info, results, season!!, episode!!)?.let {
                    match = it.result
                    kind = it.kind
                }
            }
            val storeKey = when {
                !perEntry -> key
                // Not one entry of this series, and the search worked: no other episode is there either.
                match == null && !sawTitle && failure == null -> key
                match == null -> episodeKey
                kind == EntryKind.SERIES -> key
                kind == EntryKind.SEASON -> seasonKey
                else -> episodeKey
            }
            val found = match
            if (found != null) {
                cache.store(storeKey, providerId, found.url)
                matchName = found.name
                onOutcome(SearchOutcome.HIT)
                found.url
            } else {
                // "No data" is what an extension with no results often says: a miss, though not a sure one.
                failure?.let { if (it.code != NO_DATA) throw it }
                cache.store(storeKey, providerId, null)
                onOutcome(SearchOutcome.MISS)
                null
            }
        }
        is MatchCache.Entry.Miss -> null
        is MatchCache.Entry.Hit -> hit.url.also { onOutcome(SearchOutcome.HIT) }
    }
    if (url == null) return null
    val details = try {
        client.details(providerId, url, timeoutMs)
    } catch (e: EngineException) {
        if (e.status == 404 || e.code == NO_DATA) {
            cache.forget(
                when (kind) {
                    EntryKind.SERIES -> key
                    EntryKind.SEASON -> seasonKey
                    EntryKind.EPISODE -> episodeKey
                },
                providerId,
            )
            return null
        }
        throw e
    }
    // Many sites give the year only on the title's own page. The rule is pickMatch's: two or
    // more years off is another film (a 2019 talk called "Matrix"). Not for series, where
    // sites often give a season's year.
    if (type == "movie" && !kitsu && isAnotherYear(details.year, info.year)) {
        cache.store(key, providerId, null)
        return null
    }
    return when {
        kitsu && id.episode == null -> details.movieData
            ?: details.episodes.singleOrNull()?.data
        kitsu -> pickAnimeEpisode(details, info.names.firstOrNull() ?: "", matchName, id.episode!!)?.data
        // Some sites hand a film over as its only episode (Kinoger).
        type == "movie" -> details.movieData ?: details.episodes.singleOrNull()?.data
        type == "series" && kind == EntryKind.EPISODE ->
            details.movieData ?: pickEpisode(details, id.season!!, id.episode!!)?.data
        type == "series" && kind == EntryKind.SEASON ->
            pickSeasonEntryEpisode(details, id.season!!, id.episode!!)?.data
        type == "series" -> pickEpisode(details, id.season!!, id.episode!!)?.data
        else -> null
    }
}

/** Both years known and two or more apart. An impossible year (0, or Kellerkino's "19991999") counts as unknown. */
internal fun isAnotherYear(found: Int?, wanted: Int?): Boolean =
    found != null && wanted != null && found in 1880..2100 && kotlin.math.abs(found - wanted) >= 2
