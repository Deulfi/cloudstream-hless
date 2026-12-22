package com.lagradost.hless

/**
 * A film, or one episode of a series. [title] is an IMDb id (`tt123`) or a Kitsu one
 * (`kitsu:123`); Kitsu has an entry per season, so its episodes come without [season].
 */
data class StremioId(val title: String, val season: Int? = null, val episode: Int? = null) {
    val isKitsu: Boolean get() = title.startsWith("kitsu:")
}

/**
 * Null when the id is malformed or does not fit the type. A Kitsu id of any type but movie may
 * have an episode; without one it is a film.
 */
fun parseStremioId(type: String, id: String): StremioId? {
    if (type == "movie" && IMDB_MOVIE.matches(id)) return StremioId(id)
    if (type == "series") {
        IMDB_EPISODE.matchEntire(id)?.destructured?.let { (title, season, episode) ->
            return StremioId(title, season.toIntOrNull() ?: return null, episode.toIntOrNull() ?: return null)
        }
    }
    if (type !in setOf("movie", "series", "anime")) return null
    val (title, episode) = KITSU.matchEntire(id)?.destructured ?: return null
    return when {
        episode.isEmpty() -> StremioId(title)
        type == "movie" -> null
        else -> StremioId(title, episode = episode.toIntOrNull() ?: return null)
    }
}

private val IMDB_MOVIE = Regex("""tt\d+""")
private val IMDB_EPISODE = Regex("""(tt\d+):(\d+):(\d+)""")
private val KITSU = Regex("""(kitsu:\d+)(?::(\d+))?""")
