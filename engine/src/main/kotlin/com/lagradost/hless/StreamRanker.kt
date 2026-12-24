package com.lagradost.hless

import com.lagradost.macos.models.ProviderInfoDto
import java.util.EnumMap

/** Why a link did not end up in the list; counted, never shown. */
enum class DropReason {
    TORRENT, NOT_HTTP, SPLIT_AUDIO, DRM_NO_MEDIAFLOW, HOSTER_OFF, OTHER_LANGUAGE,
    BELOW_MIN_QUALITY, ABOVE_MAX_QUALITY, DUPLICATE, OVER_CAP,
}

/** One ranked stream with the metadata the ranker needs. */
data class Candidate(
    val stream: StremioStream,
    val providerName: String,
    /** The link's own language, or else its provider's. */
    val providerLanguage: String?,
    /** The highest height; <= 0 and 400 are unknown (see [knownHeight]). */
    val quality: Int,
    /** The original link URL, before MediaFlow. */
    val url: String,
    /** The lowest height of a master's variants; the same as [quality] otherwise. */
    val lowQuality: Int = quality,
    val sizeBytes: Long? = null,
)

/** The primary order of the list; the provider-first list always wins before it. */
enum class SortMode { LANG, QUALITY, PROVIDER, SIZE }

/** Which providers are asked, and which of their streams are listed in what order. */
data class RankSettings(
    /** The languages wanted, the most important first; empty = all. */
    val langs: List<String> = emptyList(),
    /** Hide streams whose highest known height is below this. 0 = off. Unknown heights are kept. */
    val minQuality: Int = 0,
    /** Hide streams whose lowest known height is above this. 0 = off. Unknown heights are kept. */
    val maxQuality: Int = 0,
    val maxPerProvider: Int = 6,
    val maxStreams: Int = 40,
    val providersDeny: List<String> = emptyList(),
    val providersAllow: List<String> = emptyList(),
    val providersFirst: List<String> = emptyList(),
    val sort: SortMode = SortMode.LANG,
    /** The person's provider order from the configuration page; empty = the engine's. */
    val order: List<String> = emptyList(),
    /** Search the providers that usually find something first, and wait only for those. Off: exactly [order]. */
    val smart: Boolean = true,
    /** Hosters (the `source` of a link) the person switched off. */
    val hostersOff: List<String> = emptyList(),
)

class RankResult(val streams: List<StremioStream>, val dropped: Map<DropReason, Int>)

/** Whether a provider is asked at all (before any engine call). */
fun askProvider(name: String, settings: RankSettings): Boolean {
    fun List<String>.hasName() = any { it.equals(name, ignoreCase = true) }
    return !settings.providersDeny.hasName() && (settings.providersAllow.isEmpty() || settings.providersAllow.hasName())
}

/** The same, and the provider's language is one the person picked. */
fun askProvider(provider: ProviderInfoDto, settings: RankSettings): Boolean =
    askProvider(provider.name, settings) && wantsLanguage(provider.language, settings.langs)

/** Whether [langs] lets streams in this language through. Empty lets all through; an unknown language always passes. */
fun wantsLanguage(language: String?, langs: List<String>): Boolean =
    langs.isEmpty() || languageCode(language) == null || langIndex(language, langs) < langs.size

/**
 * Filters by height, sorts, keeps only the best-ranked copy of a URL, and cuts at the
 * limits per provider and in all (0: none). Unknown heights sort after known ones and are never
 * filtered out.
 */
fun rank(candidates: List<Candidate>, settings: RankSettings): RankResult {
    val dropped = EnumMap<DropReason, Int>(DropReason::class.java)
    fun drop(reason: DropReason) {
        dropped.merge(reason, 1, Int::plus)
    }

    val filtered = ArrayList<Candidate>()
    for (candidate in candidates) {
        val top = knownHeight(candidate.quality)
        val low = knownHeight(candidate.lowQuality) ?: top
        when {
            top != null && settings.minQuality > 0 && top < settings.minQuality -> drop(DropReason.BELOW_MIN_QUALITY)
            low != null && settings.maxQuality > 0 && low > settings.maxQuality -> drop(DropReason.ABOVE_MAX_QUALITY)
            else -> filtered += candidate
        }
    }
    // Sorted before deduplicating, so the copy kept is the best-ranked one (provider first, language).
    val seen = HashSet<String>()
    val sorted = filtered.sortedWith(order(settings)).filter { candidate ->
        seen.add(candidate.url).also { if (!it) drop(DropReason.DUPLICATE) }
    }
    val kept = HashMap<String, Int>()
    val out = ArrayList<StremioStream>()
    for (candidate in sorted) {
        val count = kept[candidate.providerName] ?: 0
        if (settings.maxStreams in 1..out.size || settings.maxPerProvider in 1..count) {
            drop(DropReason.OVER_CAP)
            continue
        }
        kept[candidate.providerName] = count + 1
        out += candidate.stream
    }
    return RankResult(out, dropped)
}

private fun order(settings: RankSettings): Comparator<Candidate> {
    val first = compareBy<Candidate> { firstIndex(it.providerName, settings.providersFirst) }
    val byLang = compareBy<Candidate> { langIndex(it.providerLanguage, settings.langs) }
    val byHeight = compareByDescending<Candidate> { knownHeight(it.quality) ?: 0 }
    val bySize = compareByDescending<Candidate> { it.sizeBytes ?: -1L }
    val byName = compareBy<Candidate> { it.providerName }
    return when (settings.sort) {
        SortMode.LANG -> first.then(byLang).then(byHeight).then(byName)
        SortMode.QUALITY -> first.then(byHeight).then(byLang).then(byName)
        SortMode.PROVIDER -> first.then(byName).then(byLang).then(byHeight)
        SortMode.SIZE -> first.then(bySize).then(byHeight).then(byLang).then(byName)
    }
}

private fun firstIndex(name: String, first: List<String>): Int {
    val index = first.indexOfFirst { it.equals(name, ignoreCase = true) }
    return if (index >= 0) index else first.size
}

internal fun langIndex(language: String?, langs: List<String>): Int {
    val code = languageCode(language) ?: return langs.size
    val index = langs.indexOfFirst { languageCode(it) == code }
    return if (index >= 0) index else langs.size
}
