package com.lagradost.hless

import com.lagradost.macos.models.StreamLinkDto

/** One engine link with what a probe found out about it. */
data class Item(val link: StreamLinkDto, val facts: LinkFacts? = null)

/**
 * Folds the variant playlists of an HLS master into the master.
 *
 * Extensions often return a master playlist and, again, each of its variants
 * as separate links. Within one provider's links, a group is the HLS links
 * with the same source name and host (and the same name, if that tells the
 * language: a German and an English version stay apart). If a probe confirmed a master in the
 * group, the group keeps that master (the one with the most variants) and
 * drops its other masters, its media playlists, and unprobed links whose
 * height is one of the master's. A group without a confirmed master is left
 * alone: showing duplicates beats hiding a working link.
 *
 * [keepVariants] switches folding off.
 */
fun fold(items: List<Item>, keepVariants: Boolean): List<Item> {
    if (keepVariants) return items
    val dropped = HashSet<Int>()
    val groups = items.withIndex()
        .filter { it.value.link.type == "M3U8" }
        .groupBy { (_, item) -> Triple(item.link.source, hostOf(item.link.url), item.link.name.takeIf { linkLanguage(it) != null }) }
    for (members in groups.values) {
        val keep = members.filter { it.value.facts?.kind == Kind.MASTER }
            .maxByOrNull { it.value.facts?.heights.orEmpty().size } ?: continue
        val heights = keep.value.facts?.heights.orEmpty()
        for (member in members) {
            if (member.index == keep.index) continue
            val facts = member.value.facts
            // A variant is dropped when its quality is one the master offers. A link of a
            // quality the master does not have (a separate 1080p next to a 720p master) stays.
            val covered = knownHeight(member.value.link.quality)?.let { qualityClass(0, it) in heights }
            val drop = when (facts?.kind) {
                Kind.MASTER -> true
                Kind.MEDIA -> covered ?: heights.isNotEmpty()
                null -> covered == true
                else -> false
            }
            if (drop) dropped += member.index
        }
    }
    return items.filterIndexed { index, _ -> index !in dropped }
}
