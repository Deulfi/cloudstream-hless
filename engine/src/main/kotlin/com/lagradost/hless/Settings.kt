package com.lagradost.hless

/** Whether the variants of an HLS master are folded into it or listed too. */
enum class Variants { FOLD, ALL }

/** The value called [name], in any case; null when there is none. */
internal inline fun <reified T : Enum<T>> enumNamed(name: String?): T? =
    enumValues<T>().firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) }

/** A MediaFlow address (no trailing slash) and its password. */
data class OwnProxy(val url: String, val password: String)

/**
 * Everything that shapes one answer. The server's defaults come from the
 * environment ([fromConfig]); a person's preferences are laid over them
 * per request.
 */
data class Settings(
    val rank: RankSettings = RankSettings(),
    val display: DisplaySettings = DisplaySettings(),
    val variants: Variants = Variants.FOLD,
    /** Wrap links in MediaFlow when the server has one. */
    val proxy: Boolean = true,
    /** The person's own MediaFlow, used instead of the server's when set. */
    val ownProxy: OwnProxy? = null,
    /** Add a note to the list when results are still loading or were hidden by a filter. */
    val hint: Boolean = true,
    /** Longest wait before answering; null: the server's (`HLESS_DEADLINE_MS`). */
    val deadlineMs: Long? = null,
) {
    /** Links go through the server's MediaFlow if it has one, not as they are or through an address the person gave. */
    val serverProxy: Boolean get() = proxy && ownProxy == null

    companion object {
        fun fromConfig(): Settings = Settings(
            rank = RankSettings(
                langs = Config.langs,
                minQuality = Config.minQuality,
                maxQuality = Config.maxQuality,
                maxPerProvider = Config.maxPerProvider,
                maxStreams = Config.maxStreams,
                providersDeny = Config.providersDeny,
                providersAllow = Config.providersAllow,
                providersFirst = Config.providersFirst,
                sort = Config.sort,
            ),
            display = DisplaySettings(label = Config.label, flags = Config.flags, icons = Config.icons),
            variants = Config.variants,
            hint = Config.hint,
        )
    }
}
