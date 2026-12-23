package com.lagradost.hless

import com.lagradost.macos.models.StreamLinkDto
import com.lagradost.macos.models.SubtitleDto
import kotlin.math.roundToInt

/** Below this a probed "file" is not the video (an error page, an empty body). */
internal const val MIN_FILE_BYTES = 1_000_000L

/** No watchable video streams below this; a lower figure means the size was not the video's. */
internal const val MIN_VIDEO_KBPS = 100

/** Who a link came from. */
data class ProviderRef(val name: String, val id: String, val language: String?)

/** What the mapper needs besides the link itself. */
data class MapContext(
    /** The title line of the description (`Name (2026)` or `Name S01E02`). */
    val title: String,
    /** The runtime of the title in seconds when known; turns a file size into a bitrate. */
    val runtimeSec: Double?,
    val display: DisplaySettings,
    /** Lower-cased hoster names (the `source` of a link) the person switched off. */
    val hostersOff: Set<String> = emptySet(),
    /** The MediaFlow URL for a link, or null to hand the link over as it is. */
    val mediaflow: (StreamLinkDto) -> String? = { null },
    /** The languages the person picked; empty = all. */
    val langs: List<String> = emptyList(),
)

sealed interface MapResult {
    class Stream(val candidate: Candidate) : MapResult
    class Dropped(val reason: DropReason) : MapResult
}

/**
 * Maps one engine link to a Stremio stream, or says why it must be dropped:
 * torrents and magnets, non-http(s) URLs, split audio/video, DRM without
 * MediaFlow.
 */
object StreamMapper {
    fun map(provider: ProviderRef, item: Item, subtitles: List<SubtitleDto>, ctx: MapContext): MapResult {
        val link = item.link
        if (link.type == "TORRENT" || link.type == "MAGNET") return MapResult.Dropped(DropReason.TORRENT)
        if (!link.url.startsWith("http://") && !link.url.startsWith("https://")) return MapResult.Dropped(DropReason.NOT_HTTP)
        if (link.audioTracks.isNotEmpty()) return MapResult.Dropped(DropReason.SPLIT_AUDIO)
        if (link.source.trim().lowercase() in ctx.hostersOff) return MapResult.Dropped(DropReason.HOSTER_OFF)
        val ownLanguage = linkLanguage(link.name)
        val language = ownLanguage ?: provider.language
        if (!wantsLanguage(language, ctx.langs)) return MapResult.Dropped(DropReason.OTHER_LANGUAGE)
        val proxy = ctx.mediaflow(link)
        if (link.drm != null && proxy == null) return MapResult.Dropped(DropReason.DRM_NO_MEDIAFLOW)

        val facts = item.facts
        val heights = facts?.heights.orEmpty().ifEmpty { listOfNotNull(knownHeight(link.quality)) }
        val fileBytes = facts?.sizeBytes
        val fileKbps = if (fileBytes != null && ctx.runtimeSec != null) (fileBytes * 8 / ctx.runtimeSec / 1000).roundToInt() else null
        // A size no video of this length could have (an error page, a redirect's body, a
        // host answering 0) is not the file's: show nothing rather than "0 MB · ~0.0 Mbps".
        val sizeBytes = fileBytes?.takeIf { it >= MIN_FILE_BYTES && (fileKbps == null || fileKbps >= MIN_VIDEO_KBPS) }
        val bitrateKbps = if (sizeBytes != null) fileKbps else facts?.topBandwidthKbps?.takeIf { it >= MIN_VIDEO_KBPS }

        val streamSubtitles = subtitles
            .filter { it.url.startsWith("http://") || it.url.startsWith("https://") }
            .mapIndexed { index, subtitle -> StremioSubtitle(index.toString(), subtitle.url, subtitle.language) }
        val data = DisplayData(
            title = ctx.title,
            heights = heights,
            type = link.type,
            provider = provider.name,
            source = link.source,
            language = language,
            sizeBytes = sizeBytes,
            bitrateKbps = bitrateKbps,
            subtitleLanguages = streamSubtitles.map { it.lang },
        )
        // The binge group uses the link's own label, not the probe's, so it stays
        // the same whether or not a probe worked.
        val bingeGroup = "hless|${provider.id}|${link.source}|${knownHeight(link.quality) ?: 0}" +
            ownLanguage?.let { "|$it" }.orEmpty()

        // Every player takes a plain https link as it is.
        val direct = proxy != null || link.headers.isEmpty() && link.url.startsWith("https://")
        val stream = StremioStream(
            name = renderName(data, ctx.display),
            description = renderDescription(data, ctx.display),
            url = proxy ?: link.url,
            behaviorHints = StreamHints(
                notWebReady = if (direct) null else true,
                bingeGroup = bingeGroup,
                proxyHeaders = if (direct) null else ProxyHeaders(link.headers),
                videoSize = sizeBytes,
            ),
            subtitles = streamSubtitles.ifEmpty { null },
        )
        return MapResult.Stream(
            Candidate(
                stream = stream,
                providerName = provider.name,
                providerLanguage = language,
                quality = heights.maxOrNull() ?: link.quality,
                url = link.url,
                lowQuality = heights.minOrNull() ?: link.quality,
                sizeBytes = sizeBytes,
            ),
        )
    }
}
