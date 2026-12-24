package com.lagradost.hless

/** The server's settings, read from [env]; [Config] has those of the real environment. */
class ConfigValues(private val env: Map<String, String>) {
    val port: Int = int("HLESS_PORT", 7000)
    val enginePort: Int = int("HLESS_ENGINE_PORT", 17171)
    val secret: String? = text("HLESS_SECRET")
    val publicUrl: String? = url("HLESS_PUBLIC_URL")
    /** The name Stremio shows, e.g. "Hless - dev" for a second install. */
    val addonName: String = text("HLESS_NAME") ?: "Hless"
    val repos: List<String> = list("HLESS_REPOS").map { it.removeSuffix("/") }
    val plugins: List<String> = list("HLESS_PLUGINS", listOf("*"))
    val deadlineMs: Long = long("HLESS_DEADLINE_MS", 15_000)
    val mediaflowUrl: String? = url("HLESS_MEDIAFLOW_URL")
    val mediaflowPassword: String? = text("HLESS_MEDIAFLOW_PASSWORD")
    val tmdbKey: String? = text("HLESS_TMDB_KEY")
    val langs: List<String> = list("HLESS_LANGS").mapNotNull(::languageCode).distinct()
    val minQuality: Int = int("HLESS_MIN_QUALITY", 0)
    val maxPerProvider: Int = int("HLESS_MAX_PER_PROVIDER", 6)
    val maxStreams: Int = int("HLESS_MAX_STREAMS", 40)
    val providersDeny: List<String> = list("HLESS_PROVIDERS_DENY")
    val providersAllow: List<String> = list("HLESS_PROVIDERS_ALLOW")
    val providersFirst: List<String> = list("HLESS_PROVIDERS_FIRST")
    val animeAudio: String = text("HLESS_ANIME_AUDIO") ?: "sub"
    val solverUrl: String? = url("HLESS_SOLVER_URL")
    val solverTimeoutMs: Long = long("HLESS_SOLVER_TIMEOUT_MS", 60_000)
    val solverCooldownMs: Long = long("HLESS_SOLVER_COOLDOWN_MS", 600_000)
    /** 0 = ask the solver how many it can run at once (its /health), else 2. */
    val solverConcurrency: Int = int("HLESS_SOLVER_CONCURRENCY", 0)
    val label: String = text("HLESS_LABEL")?.take(20) ?: "大 Hless"
    val flags: FlagMode = choice("HLESS_FLAGS", FlagMode.EMOJI)
    val icons: Boolean = flag("HLESS_ICONS", true)
    val variants: Variants = choice("HLESS_VARIANTS", Variants.FOLD)
    val maxQuality: Int = int("HLESS_MAX_QUALITY", 0)
    val sort: SortMode = choice("HLESS_SORT", SortMode.LANG)
    val minWaitMs: Long = long("HLESS_MIN_WAIT_MS", 4_000)
    val quietMs: Long = long("HLESS_QUIET_MS", 2_000)
    val hint: Boolean = flag("HLESS_HINT", true)
    val emptyWaitMs: Long = long("HLESS_EMPTY_WAIT_MS", 10_000)
    val shared: Boolean = flag("HLESS_SHARED", false)
    val mediaflowEncrypt: Boolean = flag("HLESS_MEDIAFLOW_ENCRYPT", true)
    /** Stream requests per minute per address; 0 = no limit. A shared server gets one by default. */
    val rateLimit: Int = int("HLESS_RATE_LIMIT", if (shared) 30 else 0).coerceAtLeast(0)
    val trustedProxies: TrustedProxies = text("HLESS_TRUSTED_PROXIES")?.let { value ->
        try {
            TrustedProxies.parse(value.split(","))
        } catch (e: IllegalArgumentException) {
            error("HLESS_TRUSTED_PROXIES: ${e.message}")
        }
    } ?: TrustedProxies.DEFAULT
    /** Extensions may reach loopback, LAN and other non-public addresses (a provider for a server at home). */
    val extensionsLan: Boolean = flag("HLESS_EXTENSIONS_LAN", false)
    /** The engine updates installed extensions by itself; off keeps the versions installed. */
    val extensionUpdates: Boolean = flag("HLESS_EXTENSION_UPDATES", true)
    /** Run the engine and its extensions in a bubblewrap child process (docs/linux-sandbox.md). */
    val sandbox: SandboxMode = text("HLESS_SANDBOX")?.let {
        SandboxMode.parse(it) ?: error("HLESS_SANDBOX must be auto, on or off, got '$it'")
    } ?: SandboxMode.AUTO

    /**
     * Settings that are ignored, or that put something at risk on a shared server; logged at startup.
     * Never refused: a server that ran yesterday must still start today.
     */
    fun warnings(): List<String> = buildList {
        for (language in list("HLESS_LANGS").filter { languageCode(it) == null }) {
            add("HLESS_LANGS: '$language' is not a language code such as en, so it is ignored")
        }
        if (shared && mediaflowUrl != null && mediaflowPassword != null && !mediaflowEncrypt) {
            add("HLESS_SHARED is on and HLESS_MEDIAFLOW_ENCRYPT is off: every player gets your MediaFlow password in its stream URLs")
        }
        if (shared && secret == null) {
            add("HLESS_SHARED is on and HLESS_SECRET is not set: anyone who finds this server can use it")
        }
    }

    private fun text(name: String): String? = env[name]?.trim()?.ifEmpty { null }

    /** An address; one without `http://` in front, such as `192.168.1.10:8888`, gets it. */
    private fun url(name: String): String? = text(name)?.removeSuffix("/")?.let { if ("://" in it) it else "http://$it" }

    private fun list(name: String, default: List<String> = emptyList()): List<String> =
        text(name)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: default

    private fun int(name: String, default: Int): Int {
        val value = text(name) ?: return default
        return value.toIntOrNull() ?: error("$name must be a whole number, got '$value'")
    }

    private fun long(name: String, default: Long): Long {
        val value = text(name) ?: return default
        return value.toLongOrNull() ?: error("$name must be a whole number, got '$value'")
    }

    private fun flag(name: String, default: Boolean): Boolean {
        val value = text(name) ?: return default
        return when (value.lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> error("$name must be true or false, got '$value'")
        }
    }

    private inline fun <reified T : Enum<T>> choice(name: String, default: T): T {
        val value = text(name) ?: return default
        return enumNamed<T>(value)
            ?: error("$name must be one of ${enumValues<T>().joinToString { it.name.lowercase() }}, got '$value'")
    }
}

/** Process-wide configuration, read once from the environment. */
val Config: ConfigValues by lazy { ConfigValues(System.getenv()) }
