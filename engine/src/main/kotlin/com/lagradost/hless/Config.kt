package com.lagradost.hless

/**
 * Parsed hless configuration. One constructor so tests can pass a fixed env
 * map; [Config] is the one built from the real environment.
 */
class ConfigValues(env: Map<String, String>) {
    val port: Int = intVar(env, "HLESS_PORT", 7000)
    val enginePort: Int = intVar(env, "HLESS_ENGINE_PORT", 17171)
    val secret: String? = strVar(env, "HLESS_SECRET")
    val publicUrl: String? = strVar(env, "HLESS_PUBLIC_URL")?.let(::stripTrailingSlash)
    /** The name Stremio shows, e.g. "Hless - dev" for a second install. */
    val addonName: String = strVar(env, "HLESS_NAME") ?: "Hless"
    val repos: List<String> = listVar(env, "HLESS_REPOS", emptyList()).map(::stripTrailingSlash)
    val plugins: List<String> = listVar(env, "HLESS_PLUGINS", listOf("*"))
    val deadlineMs: Long = longVar(env, "HLESS_DEADLINE_MS", 15_000)
    val mediaflowUrl: String? = strVar(env, "HLESS_MEDIAFLOW_URL")?.let(::stripTrailingSlash)
    val mediaflowPassword: String? = strVar(env, "HLESS_MEDIAFLOW_PASSWORD")
    val tmdbKey: String? = strVar(env, "HLESS_TMDB_KEY")
    val langs: List<String> = listVar(env, "HLESS_LANGS", listOf("en"))
    val minQuality: Int = intVar(env, "HLESS_MIN_QUALITY", 0)
    val maxPerProvider: Int = intVar(env, "HLESS_MAX_PER_PROVIDER", 6)
    val maxStreams: Int = intVar(env, "HLESS_MAX_STREAMS", 40)
    val providersDeny: List<String> = listVar(env, "HLESS_PROVIDERS_DENY", emptyList())
    val providersAllow: List<String> = listVar(env, "HLESS_PROVIDERS_ALLOW", emptyList())
    val providersFirst: List<String> = listVar(env, "HLESS_PROVIDERS_FIRST", emptyList())
    val animeAudio: String = strVar(env, "HLESS_ANIME_AUDIO") ?: "sub"
    val solverUrl: String? = strVar(env, "HLESS_SOLVER_URL")?.let(::stripTrailingSlash)
    val solverTimeoutMs: Long = longVar(env, "HLESS_SOLVER_TIMEOUT_MS", 60_000)
    val solverCooldownMs: Long = longVar(env, "HLESS_SOLVER_COOLDOWN_MS", 600_000)
    /** 0 = ask the solver how many it can run at once (its /health), else 2. */
    val solverConcurrency: Int = intVar(env, "HLESS_SOLVER_CONCURRENCY", 0)
    val label: String = strVar(env, "HLESS_LABEL")?.take(20) ?: "大 Hless"
    val flags: FlagMode = enumVar(env, "HLESS_FLAGS", FlagMode.EMOJI, FlagMode::parse, "emoji, code or none")
    val icons: Boolean = boolVar(env, "HLESS_ICONS", true)
    val variants: Variants = enumVar(env, "HLESS_VARIANTS", Variants.FOLD, Variants::parse, "fold or all")
    val maxQuality: Int = intVar(env, "HLESS_MAX_QUALITY", 0)
    val sort: SortMode = enumVar(env, "HLESS_SORT", SortMode.LANG, SortMode::parse, "lang, quality, provider or size")
    val minWaitMs: Long = longVar(env, "HLESS_MIN_WAIT_MS", 4_000)
    val quietMs: Long = longVar(env, "HLESS_QUIET_MS", 2_000)
    val hint: Boolean = boolVar(env, "HLESS_HINT", true)
    val emptyWaitMs: Long = longVar(env, "HLESS_EMPTY_WAIT_MS", 10_000)
    val shared: Boolean = boolVar(env, "HLESS_SHARED", false)
    val mediaflowEncrypt: Boolean = boolVar(env, "HLESS_MEDIAFLOW_ENCRYPT", true)
    /** Stream requests per minute per address; 0 = no limit. A shared server gets one by default. */
    val rateLimit: Int = intVar(env, "HLESS_RATE_LIMIT", if (shared) 30 else 0).coerceAtLeast(0)
    val trustedProxies: TrustedProxies = raw(env, "HLESS_TRUSTED_PROXIES")?.let { value ->
        try {
            TrustedProxies.parse(value.split(","))
        } catch (e: IllegalArgumentException) {
            error("HLESS_TRUSTED_PROXIES: ${e.message}")
        }
    } ?: TrustedProxies.DEFAULT
    /** Extensions may reach loopback, LAN and other non-public addresses (a provider for a server at home). */
    val extensionsLan: Boolean = boolVar(env, "HLESS_EXTENSIONS_LAN", false)
    /** The engine updates installed extensions by itself; off keeps the versions installed. */
    val extensionUpdates: Boolean = boolVar(env, "HLESS_EXTENSION_UPDATES", true)
    /** Run the engine and its extensions in a bubblewrap child process (docs/linux-sandbox.md). */
    val sandbox: SandboxMode = enumVar(env, "HLESS_SANDBOX", SandboxMode.AUTO, SandboxMode::parse, "auto, on or off")

    /**
     * Settings that work but put something at risk on a shared server; logged at startup.
     * Never refused: a server that ran yesterday must still start today.
     */
    fun warnings(): List<String> = buildList {
        if (shared && mediaflowUrl != null && mediaflowPassword != null && !mediaflowEncrypt) {
            add("HLESS_SHARED is on and HLESS_MEDIAFLOW_ENCRYPT is off: every player gets your MediaFlow password in its stream URLs")
        }
        if (shared && secret == null) {
            add("HLESS_SHARED is on and HLESS_SECRET is not set: anyone who finds this server can use it")
        }
    }

    private fun boolVar(env: Map<String, String>, name: String, default: Boolean): Boolean {
        val value = raw(env, name)?.lowercase() ?: return default
        return when (value) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> error("$name must be true or false, got '$value'")
        }
    }

    private fun <T> enumVar(
        env: Map<String, String>,
        name: String,
        default: T,
        parse: (String?) -> T?,
        allowed: String,
    ): T {
        val value = raw(env, name) ?: return default
        return parse(value) ?: error("$name must be $allowed, got '$value'")
    }

    private fun raw(env: Map<String, String>, name: String): String? =
        env[name]?.trim()?.takeIf { it.isNotEmpty() }

    private fun strVar(env: Map<String, String>, name: String): String? = raw(env, name)

    private fun intVar(env: Map<String, String>, name: String, default: Int): Int {
        val value = raw(env, name) ?: return default
        return value.toIntOrNull() ?: error("$name must be an integer, got '$value'")
    }

    private fun longVar(env: Map<String, String>, name: String, default: Long): Long {
        val value = raw(env, name) ?: return default
        return value.toLongOrNull() ?: error("$name must be a number, got '$value'")
    }

    private fun listVar(env: Map<String, String>, name: String, default: List<String>): List<String> {
        val value = raw(env, name) ?: return default
        return value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun stripTrailingSlash(value: String): String = value.removeSuffix("/")
}

/** Process-wide configuration, read once from the environment. */
val Config: ConfigValues by lazy { ConfigValues(System.getenv()) }
