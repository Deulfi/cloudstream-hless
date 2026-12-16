package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.EpisodeDto
import com.lagradost.macos.models.SearchResultDto
import me.xdrop.fuzzywuzzy.FuzzySearch

/** Lowercase, drop a trailing ` (2019)` / ` [2019]`, `&` -> `and`, keep letters and digits. */
fun normalize(title: String): String {
    val withoutYear = TRAILING_YEAR.replace(title.lowercase(), "")
    return withoutYear.replace("&", "and").filter { it.isLetterOrDigit() }
}

/** The engine meta types that may serve a Stremio type. */
fun wantedTypes(type: String): Set<String> = when (type) {
    "movie" -> setOf("Movie", "AnimeMovie", "Documentary", "Cartoon", "Others")
    "series" -> setOf("TvSeries", "Anime", "OVA", "Cartoon", "AsianDrama", "Documentary", "Others")
    else -> emptySet()
}

/** Provider tvTypes that make a provider eligible for Kitsu ids (3d). */
val kitsuProviderTypes: Set<String> = setOf("Anime", "AnimeMovie", "OVA")
/** The engine meta types that may serve a Kitsu id (3d). */
fun wantedKitsuTypes(episode: Int?): Set<String> =
    if (episode == null) setOf("AnimeMovie", "Movie", "Anime", "OVA")
    else setOf("Anime", "OVA", "TvSeries", "Cartoon")

/**
 * Scores every result against every name of [info] and returns the best one
 * whose total is at least 60, else null.
 *
 * Name: exact after normalization 70, fuzzy ratio >= 92 gives 55, else the
 * result is discarded. Type in the wanted set +15, else discarded. Year:
 * equal +15, off by one +5, off by two or more -40, missing year 0.
 *
 * For a Kitsu id ([kitsu]) the wanted set comes from
 * [wantedKitsuTypes] with the requested [episode].
 */
fun pickMatch(
    info: TitleInfo,
    type: String,
    results: List<SearchResultDto>,
    kitsu: Boolean = false,
    episode: Int? = null,
): SearchResultDto? {
    val wanted = if (kitsu) wantedKitsuTypes(episode) else wantedTypes(type)
    var best: SearchResultDto? = null
    var bestScore = 0
    for (result in results) {
        // Some sites give the year only in the name: "Violent Night 2-Eine tödliche Bescherung (2026) Film" (Kinoger).
        val resultYear = result.year ?: TRAILING_YEAR.find(result.name)?.groupValues?.get(1)?.toInt()
        // Some searches call every result a series (Kinoger) and tell only on the title's page: another
        // type counts in the same year, for less.
        val typeOk = result.type in wanted
        if (!typeOk && (resultYear == null || resultYear != info.year)) continue
        val nameScore = info.names
            .mapNotNull { name ->
                val normalized = normalize(result.name)
                val target = normalize(name)
                when {
                    normalized == target -> 70
                    // Similar spelling counts only when the numbers agree: "spiderman" is
                    // 94% of "spiderman2", and a sequel is a different film. A sequel comes out in
                    // another year, though, so the same year on both sides lets the numbers differ.
                    (digitsOf(normalized) == digitsOf(target) || (resultYear != null && resultYear == info.year)) &&
                        FuzzySearch.ratio(normalized, target) >= 92 -> 55
                    else -> null
                }
            }
            .maxOrNull()
            ?: continue
        var score = nameScore + if (typeOk) 15 else 0
        val infoYear = info.year
        if (resultYear != null && infoYear != null) {
            val diff = kotlin.math.abs(resultYear - infoYear)
            score += when {
                diff == 0 -> 15
                diff == 1 -> 5
                else -> -40
            }
        }
        if (score > bestScore) {
            bestScore = score
            best = result
        }
    }
    return if (bestScore >= 60) best else null
}

/** How a provider lists a series: as one entry, one entry per season, or one entry per episode. */
enum class EntryKind { SERIES, SEASON, EPISODE }

class EntryMatch(val result: SearchResultDto, val kind: EntryKind)

private val EPISODE_SUFFIX = Regex("""^(.*?)[\s\-–:]*s(\d{1,2})\s*e(\d{1,3})\s*$""", RegexOption.IGNORE_CASE)
private val SEASON_SUFFIX = Regex("""^(.*?)[\s\-–:]*(?:staffel|season|saison)\s*(\d{1,2})\s*$""", RegexOption.IGNORE_CASE)

private fun baseMatches(info: TitleInfo, base: String, resultYear: Int?): Boolean {
    val normalized = normalize(base)
    if (normalized.isEmpty() || info.names.none { normalize(it) == normalized }) return false
    val infoYear = info.year
    return resultYear == null || infoYear == null || kotlin.math.abs(resultYear - infoYear) < 2
}

/**
 * Some providers list a series as one entry per episode ("Fallout S01E04") or per season
 * ("Fallout - Staffel 1"), often typed as a movie. Returns the entry that is the wanted episode,
 * or else the wanted season; null when the results hold neither.
 */
fun pickSeriesEntry(info: TitleInfo, results: List<SearchResultDto>, season: Int, episode: Int): EntryMatch? {
    var seasonEntry: EntryMatch? = null
    for (r in results) {
        EPISODE_SUFFIX.find(r.name.trim())?.let { m ->
            if (m.groupValues[2].toInt() == season && m.groupValues[3].toInt() == episode &&
                baseMatches(info, m.groupValues[1], r.year)
            ) return EntryMatch(r, EntryKind.EPISODE)
        }
        if (seasonEntry == null) {
            SEASON_SUFFIX.find(r.name.trim())?.let { m ->
                if (m.groupValues[2].toInt() == season && baseMatches(info, m.groupValues[1], r.year)) {
                    seasonEntry = EntryMatch(r, EntryKind.SEASON)
                }
            }
        }
    }
    return seasonEntry
}

/** True when the results list this title's episodes one by one (so a search for a single one may help). */
fun listsEpisodes(info: TitleInfo, results: List<SearchResultDto>): Boolean =
    results.any { r -> EPISODE_SUFFIX.find(r.name.trim())?.let { baseMatches(info, it.groupValues[1], r.year) } == true }

/** True when the results hold any episode or season entry of this title. */
fun listsParts(info: TitleInfo, results: List<SearchResultDto>): Boolean = results.any { r ->
    val name = r.name.trim()
    val base = (EPISODE_SUFFIX.find(name) ?: SEASON_SUFFIX.find(name))?.groupValues?.get(1)
    // No year check: a season's entry often carries that season's year.
    base != null && baseMatches(info, base, null)
}

/** The episode of a per-season entry: its episodes often carry no season number. */
fun pickSeasonEntryEpisode(details: DetailsDto, season: Int, episode: Int): EpisodeDto? {
    val pool = details.episodes.filter { it.episode == episode && (it.season == null || it.season == season) }
    return pool.firstOrNull { it.audio == "sub" } ?: pool.firstOrNull { it.audio == null } ?: pool.firstOrNull()
}

/**
 * Finds the episode to hand to /links:
 * 1. an entry with this season and episode number;
 * 2. if no entry in the list has a season at all and season == 1: the entry
 *    with this episode number;
 * 3. else null (season not found);
 * 4. prefer audio == "sub", then audio == null, then the first.
 */
fun pickEpisode(details: DetailsDto, season: Int, episode: Int): EpisodeDto? {
    val candidates = details.episodes.filter { it.season == season && it.episode == episode }
    val pool = if (candidates.isNotEmpty()) {
        candidates
    } else if (season == 1 && details.episodes.none { it.season != null }) {
        details.episodes.filter { it.episode == episode }
    } else {
        return null
    }
    return pool.firstOrNull { it.audio == "sub" }
        ?: pool.firstOrNull { it.audio == null }
        ?: pool.first()
}

/**
 * The trailing season marker of a name, case-insensitive: `Season <n>`,
 * `<n>nd/rd/th Season`, `Part <n>`, a single digit 2-9, or the roman
 * numerals ` II`, ` III`, ` IV`. Null when the name carries none.
 */
fun seasonMarker(name: String): Int? {
    val n = name.lowercase().trim()
    SEASON_N.find(n)?.let { return it.groupValues[1].toInt() }
    ORDINAL_SEASON.find(n)?.let { return it.groupValues[1].toInt() }
    PART_N.find(n)?.let { return it.groupValues[1].toInt() }
    STANDALONE_N.find(n)?.let { return it.groupValues[1].toInt() }
    ROMAN_N.find(n)?.let { return ROMAN[it.groupValues[1]] }
    return null
}

/**
 * Finds the episode of a Kitsu entry (3d). Episodes with `season == 0` are
 * specials and are ignored throughout. Let `seasons` be the distinct seasons
 * of the remaining episodes:
 * 1. at most one season: the episode with `episode == episode`;
 * 2. several seasons and the matched result's name or the entry name ends
 *    in a season marker: that season, the episode with `episode == episode`;
 * 3. several seasons and no marker: the first season, the episode with
 *    `episode == episode`;
 * 4. nothing found by 1-3: absolute numbering - all episodes sorted by
 *    (season, episode), the one at position `episode` (1-based);
 * 5. variants of the same episode: prefer `audio == HLESS_ANIME_AUDIO`,
 *    then null, then the first.
 *
 * [matchName] is the provider's matched result name; when it carries a
 * season marker the provider lists each season as its own title, so the
 * matched result is that season and steps 2-4 are skipped.
 *
 * Known to be wrong sometimes (Kitsu splits into parts while the provider
 * counts through, and the reverse); no special cases.
 */
fun pickAnimeEpisode(
    details: DetailsDto,
    entryName: String,
    matchName: String?,
    episode: Int,
): EpisodeDto? {
    val episodes = details.episodes.filter { it.season != null && it.season != 0 }
    val seasons = episodes.mapNotNull { it.season }.toSet()
    if (seasons.size <= 1) return pickByEpisode(episodes, episode)
    val matchMarker = seasonMarker(matchName ?: "")
    if (matchMarker != null) {
        return pickByEpisode(episodes.filter { it.season == matchMarker }, episode)
            ?: pickByEpisode(episodes, episode)
    }
    val entryMarker = seasonMarker(entryName)
    if (entryMarker != null) {
        pickByEpisode(episodes.filter { it.season == entryMarker }, episode)?.let { return it }
    }
    val first = seasons.minOrNull()
    if (first != null) {
        pickByEpisode(episodes.filter { it.season == first }, episode)?.let { return it }
    }
    val sorted = episodes.sortedWith(compareBy<EpisodeDto> { e -> e.season ?: 0 }.thenBy { e -> e.episode ?: 0 })
    if (episode in 1..sorted.size) {
        val target = sorted[episode - 1]
        val targetEpisode = target.episode ?: return null
        return pickByEpisode(episodes.filter { it.season == target.season && it.episode == targetEpisode }, targetEpisode)
    }
    return null
}

private fun pickByEpisode(pool: List<EpisodeDto>, episode: Int): EpisodeDto? {
    val candidates = pool.filter { it.episode == episode }
    return candidates.firstOrNull { it.audio == Config.animeAudio }
        ?: candidates.firstOrNull { it.audio == null }
        ?: candidates.firstOrNull()
}

private fun digitsOf(text: String): String = text.filter { it.isDigit() }

private val SEASON_N = Regex("""season (\d+)\s*$""")
private val ORDINAL_SEASON = Regex("""(\d+)(?:st|nd|rd|th) season\s*$""")
private val PART_N = Regex("""part (\d+)\s*$""")
private val STANDALONE_N = Regex("""\s([2-9])\s*$""")
private val ROMAN_N = Regex("""\s+(ii|iii|iv)\s*$""")
private val ROMAN = mapOf("ii" to 2, "iii" to 3, "iv" to 4)

/** A year in brackets at the end, or before a last label such as " Film". */
private val TRAILING_YEAR = Regex("""\s*[\(\[](\d{4})[\)\]][^()\[\]]*$""")
