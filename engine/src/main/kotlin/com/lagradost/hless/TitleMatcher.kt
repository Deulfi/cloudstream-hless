package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.EpisodeDto
import com.lagradost.macos.models.SearchResultDto
import me.xdrop.fuzzywuzzy.FuzzySearch
import java.text.Normalizer
import kotlin.math.abs

/** Lowercase, drop a trailing ` (2019)` / ` [2019]`, `&` -> `and`, keep letters and digits, without accents. */
fun normalize(title: String): String {
    val withoutYear = TRAILING_YEAR.replace(title.lowercase(), "")
    // NFD writes "ō" as an "o" and an accent, which is no letter.
    return Normalizer.normalize(withoutYear.replace("&", "and"), Normalizer.Form.NFD).filter { it.isLetterOrDigit() }
}

/** The engine's types that may serve a Stremio type. */
fun wantedTypes(type: String): Set<String> = when (type) {
    "movie" -> setOf("Movie", "AnimeMovie", "Documentary", "Cartoon", "Others")
    "series" -> setOf("TvSeries", "Anime", "OVA", "Cartoon", "AsianDrama", "Documentary", "Others")
    else -> emptySet()
}

/** A provider with one of these types is asked for Kitsu ids. */
val kitsuProviderTypes: Set<String> = setOf("Anime", "AnimeMovie", "OVA")

/** The engine's types that may serve a Kitsu id: a film when it has no [episode]. */
fun wantedKitsuTypes(episode: Int?): Set<String> =
    if (episode == null) setOf("AnimeMovie", "Movie", "Anime", "OVA")
    else setOf("Anime", "OVA", "TvSeries", "Cartoon")

/**
 * The search results closest to the title, equally close ones in the site's order; none when none is close enough.
 * With [nearNeedsYear] a name that is only nearly the same counts only when both years are known, except for
 * anime, whose names are written in more than one way ("Haikyuu", "Haikyu").
 */
fun pickMatches(info: TitleInfo, wanted: Set<String>, results: List<SearchResultDto>, nearNeedsYear: Boolean): List<SearchResultDto> {
    val scored = results.map { it to score(info, wanted, it, nearNeedsYear) }.filter { (_, score) -> score >= 60 }
    val best = scored.maxOfOrNull { (_, score) -> score }
    return scored.filter { (_, score) -> score == best }.map { it.first }
}

/**
 * The name counts 70 points when it is the same after [normalize] and 55 when it is nearly the same,
 * a wanted type 15, the same year 15, the year before or after 5, any other year -40.
 */
private fun score(info: TitleInfo, wanted: Set<String>, result: SearchResultDto, nearNeedsYear: Boolean): Int {
    // Some sites give the year only in the name: "Violent Night 2-Eine tödliche Bescherung (2026) Film" (Kinoger).
    val year = realYear(result.year) ?: TRAILING_YEAR.find(result.name)?.groupValues?.get(1)?.toInt()
    val sameYear = year != null && year == info.year
    // Some searches call every result a series (Kinoger) and tell only on the title's page: another
    // type counts in the same year, for less.
    val typeOk = result.type in wanted
    if (!typeOk && !sameYear) return 0
    val nearCounts = !nearNeedsYear || result.type in kitsuProviderTypes || year != null && info.year != null
    val name = normalize(result.name)
    val nameScore = info.names.maxOf {
        val target = normalize(it)
        when {
            name == target -> 70
            // Similar spelling counts only when the numbers agree: "spiderman" is
            // 94% of "spiderman2", and a sequel is a different film. A sequel comes out in
            // another year, though, so the same year on both sides lets the numbers differ.
            nearCounts && (sameYear || digitsOf(name) == digitsOf(target)) && FuzzySearch.ratio(name, target) >= 92 -> 55
            else -> 0
        }
    }
    val yearScore = when {
        year == null || info.year == null -> 0
        sameYear -> 15
        abs(year - info.year) == 1 -> 5
        else -> -40
    }
    return nameScore + (if (typeOk) 15 else 0) + yearScore
}

private fun digitsOf(text: String): String = text.filter { it.isDigit() }

/** How a provider lists a series: as one entry, one entry per season, or one entry per episode. */
enum class EntryKind { SERIES, SEASON, EPISODE }

/** A provider's entry for a title; [name] is null when the address was remembered. */
class EntryMatch(val url: String, val kind: EntryKind, val name: String? = null)

/** What an entry's name says when it is one part of a series: "Fallout S01E04", or "Fallout - Staffel 1" with no episode. */
private class SeriesPart(val title: String, val season: Int, val episode: Int?)

private fun partOf(entryName: String): SeriesPart? {
    val name = entryName.trim()
    val match = EPISODE_SUFFIX.find(name) ?: SEASON_SUFFIX.find(name) ?: return null
    val (title, season) = match.destructured
    return SeriesPart(title, season.toInt(), match.groupValues.getOrNull(3)?.toInt())
}

private val EPISODE_SUFFIX = Regex("""^(.*?)[\s\-–:]*s(\d{1,2})\s*e(\d{1,3})\s*$""", RegexOption.IGNORE_CASE)
private val SEASON_SUFFIX = Regex("""^(.*?)[\s\-–:]*(?:staffel|season|saison)\s*(\d{1,2})\s*$""", RegexOption.IGNORE_CASE)

private fun isTitle(info: TitleInfo, name: String): Boolean {
    val normalized = normalize(name)
    return normalized.isNotEmpty() && info.names.any { normalize(it) == normalized }
}

/**
 * Some providers list a series as one entry per episode ("Fallout S01E04") or per season
 * ("Fallout - Staffel 1"), often typed as a movie. Returns the entry that is the wanted episode,
 * or else the wanted season; null when the results hold neither.
 */
fun pickSeriesEntry(info: TitleInfo, results: List<SearchResultDto>, season: Int, episode: Int): EntryMatch? {
    fun entry(wantedEpisode: Int?) = results.firstOrNull { result ->
        val part = partOf(result.name)
        part != null && part.season == season && part.episode == wantedEpisode &&
            isTitle(info, part.title) && !isAnotherYear(result.year, info.year)
    }
    return entry(episode)?.let { EntryMatch(it.url, EntryKind.EPISODE, it.name) }
        ?: entry(null)?.let { EntryMatch(it.url, EntryKind.SEASON, it.name) }
}

/** True when the results list this title's episodes one by one (so a search for a single one may help). */
fun listsEpisodes(info: TitleInfo, results: List<SearchResultDto>): Boolean = results.any { result ->
    val part = partOf(result.name)
    part?.episode != null && isTitle(info, part.title) && !isAnotherYear(result.year, info.year)
}

/** True when the results hold any episode or season entry of this title. */
fun listsParts(info: TitleInfo, results: List<SearchResultDto>): Boolean =
    // No year check: a season's entry often carries that season's year.
    results.any { result -> partOf(result.name)?.let { isTitle(info, it.title) } == true }

/** Both years known and two or more apart. */
internal fun isAnotherYear(found: Int?, wanted: Int?): Boolean {
    val year = realYear(found)
    return year != null && wanted != null && abs(year - wanted) >= 2
}

/** The year a site gives, null for an impossible one such as 0. Kellerkino writes "19991999" for 1999. */
private fun realYear(year: Int?): Int? = year?.toString()?.take(4)?.toInt()?.takeIf { it in 1880..2100 }

/** Of the versions of one episode the one with this [audio], else one that does not say, else any. */
private fun List<EpisodeDto>.withAudio(audio: String = "sub"): EpisodeDto? =
    firstOrNull { it.audio == audio } ?: firstOrNull { it.audio == null } ?: firstOrNull()

/** The episode of a series entry. A list without any season numbers is season 1. */
fun pickEpisode(details: DetailsDto, season: Int, episode: Int): EpisodeDto? {
    val onlySeason = season == 1 && details.episodes.all { it.season == null }
    return details.episodes.filter { it.episode == episode && (it.season == season || onlySeason) }.withAudio()
}

/** The episode of a per-season entry: its episodes often carry no season number. */
fun pickSeasonEntryEpisode(details: DetailsDto, season: Int, episode: Int): EpisodeDto? =
    details.episodes.filter { it.episode == episode && (it.season == null || it.season == season) }.withAudio()

/**
 * The episode of a Kitsu entry, whose ids carry no season. Of several seasons it takes the one
 * that the name of the search result ([matchName]) or else of the entry ends in, or the first;
 * an episode not found there is counted through all of them.
 *
 * Known to be wrong sometimes (Kitsu splits into parts while the provider
 * counts through, and the reverse); no special cases.
 */
fun pickAnimeEpisode(details: DetailsDto, entryName: String, matchName: String?, episode: Int): EpisodeDto? {
    // Season 0 holds the specials.
    val numbered = details.episodes.filter { it.episode != null && it.season != 0 }
    val episodes = numbered.filter { it.season != null }.ifEmpty { numbered }
    val candidates = episodes.filter { it.episode == episode }
    fun inSeason(season: Int?) = candidates.filter { it.season == season }.withAudio(Config.animeAudio)

    val seasons = episodes.mapNotNull { it.season }.distinct()
    if (seasons.size <= 1) return candidates.withAudio(Config.animeAudio)
    seasonMarker(matchName.orEmpty())?.let { return inSeason(it) ?: candidates.withAudio(Config.animeAudio) }
    seasonMarker(entryName)?.let(::inSeason)?.let { return it }
    inSeason(seasons.min())?.let { return it }

    val counted = episodes.distinctBy { it.season to it.episode }
        .sortedWith(compareBy({ it.season }, { it.episode }))
        .getOrNull(episode - 1) ?: return null
    return episodes.filter { it.season == counted.season && it.episode == counted.episode }.withAudio(Config.animeAudio)
}

/** The season a name ends in: `Season 2`, `2nd Season`, `Part 2`, a lone digit from 2 to 9, or ` II` to ` IV`. */
fun seasonMarker(name: String): Int? {
    val n = name.lowercase().trim()
    val number = SEASON_NUMBERS.firstNotNullOfOrNull { it.find(n) }?.groupValues?.get(1) ?: return null
    return ROMAN[number] ?: number.toIntOrNull()
}

private val SEASON_NUMBERS = listOf(
    Regex("""season (\d+)$"""),
    Regex("""(\d+)(?:st|nd|rd|th) season$"""),
    Regex("""part (\d+)$"""),
    Regex("""\s([2-9]|ii|iii|iv)$"""),
)
private val ROMAN = mapOf("ii" to 2, "iii" to 3, "iv" to 4)

/** A year in brackets at the end, or before a last label such as " Film". */
private val TRAILING_YEAR = Regex("""\s*[\(\[](\d{4})[\)\]][^()\[\]]*$""")
