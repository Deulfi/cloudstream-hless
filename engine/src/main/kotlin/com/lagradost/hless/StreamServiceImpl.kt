package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.ProviderInfoDto
import com.lagradost.macos.models.StreamLinkDto
import com.lagradost.macos.models.SubtitleDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Asks the providers. The unit of work is one provider for one title: it is
 * started once, kept for a while, and shared by every request that wants it,
 * whatever that request's settings are. A request asks for the providers its
 * settings allow, in the order that gets the useful ones answered first (see
 * [order]), waits for the ones that matter (see [settle]), and renders the
 * answer with its own settings. Providers still running when a request answers
 * keep going and are there for the next one.
 */
class StreamServiceImpl(
    private val client: EngineClient,
    private val titles: TitleLookup = TitleSource(),
    private val prober: Prober = LinkProbe(SafeFetch(allowPrivate = Config.extensionsLan)),
    private val deadlineMs: Long = Config.deadlineMs,
    /** After the deadline, how much longer to wait while there is nothing at all to show. */
    private val emptyWaitMs: Long = Config.emptyWaitMs,
    private val minWaitMs: Long = Config.minWaitMs,
    private val quietMs: Long = Config.quietMs,
    private val clock: () -> Long = System::currentTimeMillis,
    private val stats: ProviderStats = ProviderStats(),
    private val prefetch: Boolean = true,
    /**
     * How long a search may keep its place in the search gate; a provider that waits for a
     * blocked site must not hold it for a minute.
     */
    private val gateHoldMs: Long = 8_000L,
    /** Which page of which provider belongs to a title. */
    private val matches: MatchCache = MatchCache(HlessStores.matchStore),
    /** One provider's whole work for one title, the wait for a search place included. */
    private val providerTimeoutMs: Long = 45_000L,
    /**
     * Title searches. The engine runs 8 searches at once and queues the rest in no
     * useful order; asking for 6 here keeps its queue empty, so the providers search
     * in the order of their [ProviderTask.turn].
     */
    private val searchGate: SearchGate = SearchGate(SEARCH_GATE),
    /** The provider list (60 s cache), shared with the addon's routes. */
    private val providers: ProviderCache = ProviderCache(client),
) : StreamService {

    private enum class Phase { SEARCH, LINKS, PROBE, DONE }

    /** One provider's work for one title. */
    private class ProviderTask(
        val provider: ProviderInfoDto,
        val usefulness: Usefulness,
        /** Its place among the providers of its title: of several titles, the first providers of each search first. */
        val turn: Int,
        startedAt: Long,
        /** It failed the last few times: its links are taken when they come, not waited for. */
        val failing: Boolean,
        /** Tasks whose search must be over before this one searches (the dormant providers wait for the useful ones). */
        val startAfter: List<ProviderTask>,
    ) {
        @Volatile var phase: Phase = Phase.SEARCH
        val done: Boolean get() = phase == Phase.DONE
        /** The provider has the title and is fetching or probing its links: worth waiting for. */
        val matched: Boolean get() = phase == Phase.LINKS || phase == Phase.PROBE
        /** Waiting for a search place: a timeout now says nothing about the provider itself. */
        @Volatile var queued: Boolean = false
        /** The links found so far (first without facts, then probed). */
        @Volatile var result: ProviderResult? = null
        val hasLinks: Boolean get() = result?.items?.isNotEmpty() == true
        /** Links whose probe is still running. */
        @Volatile var probing: Int = 0
        /** Has links to show, all probed: its slower hosters are taken when they come, not waited for. */
        val showable: Boolean get() = hasLinks && probing == 0
        @Volatile var lastActivityAt: Long = startedAt
        /** Set before it is [done]. */
        @Volatile var finishedAt: Long = 0L
        @Volatile var job: Job? = null
        /** A catalog title's name, set before its links. */
        @Volatile var title: String = ""
    }

    private data class TaskKey(val type: String, val id: StremioId, val providerId: String)

    private val kitsuLookup = KitsuLookup()
    /** Seals the server's MediaFlow URLs so no player sees the password; null when off. */
    private val sealer = MediaFlowSealer.fromConfig()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tasks = ConcurrentHashMap<TaskKey, ProviderTask>()

    /** Link extraction, the heavy part. */
    private val linkGate = Semaphore(16)

    init {
        scope.launch {
            while (true) {
                delay(60_000)
                val now = clock()
                for ((key, task) in tasks) {
                    if (!isFresh(task, now)) {
                        tasks.remove(key, task)
                        task.job?.cancel()
                    }
                }
            }
        }
    }

    /** Stops all provider work; for tests. */
    fun shutdown() = scope.cancel()

    private fun running() = tasks.values.count { !it.done }

    /** Titles, not providers: with 100 providers a single title is 100 tasks. */
    private fun titlesRunning() = tasks.entries.filter { !it.value.done }.distinctBy { it.key.id }.size

    override suspend fun streams(type: String, id: String, settings: Settings): StreamResult {
        val started = clock()
        if (id.startsWith("hless:")) return hlessStreams(id, settings, started)
        val parsed = parseStremioId(type, id) ?: return StreamResult(emptyList(), true)
        if (titlesRunning() >= MAX_TITLES && tasks.keys.none { it.id == parsed }) {
            // Every distinct title starts work at every provider; without a bound a client
            // asking for thousands of ids would exhaust memory and hammer the sites.
            RateLimitedLog.log("overload", "hless: too many titles running, new titles are refused for now", 60_000L)
            return StreamResult(emptyList(), false, loading = running())
        }
        if (settings.serverProxy) MediaFlow.wake(scope)
        val effectiveType = if (type != "anime") type else if (parsed.episode != null) "series" else "movie"
        val info = (if (parsed.isKitsu) kitsuLookup else titles).lookup(effectiveType, parsed.title)
            ?: return StreamResult(emptyList(), false)
        val types = if (parsed.isKitsu) kitsuProviderTypes else wantedTypes(effectiveType)
        val asked = providers.get().filter { provider ->
            provider.tvTypes.any { it in types } && askProvider(provider, settings.rank) &&
                !BlockedHosts.isBlocked(hostOf(provider.mainUrl))
        }
        val wanted = ArrayList<ProviderTask>()
        for ((provider, usefulness) in order(asked, settings.rank)) {
            // sorted: the dormant providers come last and wait for all the others to be through their search
            val before = if (usefulness == Usefulness.DORMANT) wanted.filter { it.usefulness != Usefulness.DORMANT } else emptyList()
            wanted += taskFor(provider, usefulness, turn = wanted.size, effectiveType, parsed, info, before)
        }
        evictOldFinished()
        val relevant = relevantOf(wanted)
        val complete = settle(wanted, relevant, started, settings.deadlineMs ?: deadlineMs)
        val results = wanted.mapNotNull { it.result }
        val rendered = renderStreams(
            results, titleLine(info, parsed), info.runtimeMin, settings, MediaFlow::wrap,
        )
        // Nothing to show yet: every provider still working is worth a "reopen" hint, dormant ones too.
        val waitingOn = if (wanted.none { it.hasLinks }) wanted else relevant
        val loading = if (complete) 0 else waitingOn.count { !it.done }
        println(
            "hless: $id $effectiveType: ${results.size}/${asked.size} providers answered, " +
                "${rendered.links} links, ${rendered.streams.size} shown, dropped ${rendered.dropped} " +
                "in ${String.format(Locale.ROOT, "%.1f", (clock() - started) / 1000.0)}s " +
                if (complete) "(complete)" else "(partial, working: ${stillWorking(wanted)})",
        )
        if (prefetch && settings.rank.smart) prefetchNext(effectiveType, parsed, info, wanted)
        return StreamResult(
            sealed(rendered.streams, settings), complete, loading,
            hiddenQuality = (rendered.dropped[DropReason.BELOW_MIN_QUALITY] ?: 0) + (rendered.dropped[DropReason.ABOVE_MAX_QUALITY] ?: 0),
            hiddenHoster = rendered.dropped[DropReason.HOSTER_OFF] ?: 0,
        )
    }

    /**
     * The order in which providers are started, which is the order in which they search:
     * smart (default) puts the ones that usually find something first, then the unknown
     * ones, then the ones that never did; within a class, the first language comes first, then
     * those with more hits, then the person's order. Not smart: exactly the person's order
     * (then the engine's).
     */
    private fun order(providers: List<ProviderInfoDto>, rank: RankSettings): List<Pair<ProviderInfoDto, Usefulness>> {
        val position = rank.order.withIndex().associate { it.value.lowercase() to it.index }
        // Read once: they may change while this sorts.
        val hits = if (rank.smart) providers.associate { it.name to stats.counts(it.name).hits } else emptyMap()
        return providers.map { it to if (rank.smart) stats.classify(it.name) else Usefulness.UNKNOWN }.sortedWith(
            compareBy(
                { it.second.ordinal },
                { if (rank.smart) langIndex(it.first.language, rank.langs) else 0 },
                { -(hits[it.first.name] ?: 0) },
                { position[it.first.name.lowercase()] ?: Int.MAX_VALUE },
            ),
        )
    }

    /** The tasks worth waiting for: all but the dormant ones (unless nothing else is left). */
    private fun relevantOf(wanted: List<ProviderTask>): List<ProviderTask> =
        wanted.filter { it.usefulness != Usefulness.DORMANT }.ifEmpty { wanted }

    /** hless ids: one provider's title. Waits for all its links, but no longer than the person's wait. */
    private suspend fun hlessStreams(id: String, settings: Settings, started: Long): StreamResult {
        val hless = HlessId.decode(id) ?: return StreamResult(emptyList(), true)
        val provider = providers.get().firstOrNull { it.providerId == hless.providerId }
        if (provider == null || !askProvider(provider, settings.rank)) return StreamResult(emptyList(), true)
        if (settings.serverProxy) MediaFlow.wake(scope)
        val fresh = ProviderTask(provider, Usefulness.UNKNOWN, turn = 0, clock(), failing = false, startAfter = emptyList())
        val task = shared(TaskKey("hless", StremioId(id), hless.providerId), fresh) { runCatalogTitle(it, hless) }
        val deadline = started + (settings.deadlineMs ?: deadlineMs)
        while (!task.done && clock() < deadline + if (task.hasLinks) 0L else emptyWaitMs) delay(POLL_MS)
        val complete = task.done   // read before the result, which is final once it is done
        val rendered = renderStreams(listOfNotNull(task.result), task.title, null, settings, MediaFlow::wrap)
        return StreamResult(sealed(rendered.streams, settings), complete, loading = if (complete) 0 else 1)
    }

    private suspend fun runCatalogTitle(task: ProviderTask, hless: HlessId) = finishing(task) {
        val details = client.details(hless.providerId, hless.url, timeoutMs = 20_000)
        val data = if (hless.episode != null) pickEpisode(details, hless.season ?: 1, hless.episode)?.data
        else details.movieData ?: details.episodes.singleOrNull()?.data
        if (data == null) return@finishing
        task.title = if (hless.episode != null) "${details.name} ${episodeTag(hless.season, hless.episode)}" else details.name
        task.phase = Phase.LINKS
        fetchLinks(task, data) {}
    }

    /** The streams with the server's MediaFlow URLs sealed. */
    private suspend fun sealed(streams: List<StremioStream>, settings: Settings): List<StremioStream> =
        if (sealer != null && settings.serverProxy) sealer.sealAll(streams) else streams

    /**
     * After an episode: the providers that just delivered it look up the next one's page, which
     * is remembered (on sites that list every episode by itself this saves a search). Not its
     * links: they expire within minutes, long before the episode is over. Not under load.
     */
    private fun prefetchNext(type: String, id: StremioId, info: TitleInfo, answered: List<ProviderTask>) {
        if (id.season == null || id.episode == null || titlesRunning() >= MAX_TITLES / 2) return
        val next = id.copy(episode = id.episode + 1)
        for (task in answered.filter { it.hasLinks }) {
            val providerId = task.provider.providerId
            if (tasks.containsKey(TaskKey(type, next, providerId))) continue
            scope.launch {
                // Only a preparation: whatever fails here, the request for the episode itself will tell.
                runCatching { withSearchPlace(turn = Int.MAX_VALUE) { resolveData(it, providerId, type, next, info, matches, it::take) } }
            }
        }
    }

    /** Keeps at most [MAX_TASKS] finished tasks, dropping the ones that finished longest ago. */
    private fun evictOldFinished() {
        val excess = tasks.size - MAX_TASKS
        if (excess <= 0) return
        tasks.entries.filter { it.value.done }.sortedBy { it.value.finishedAt }.take(excess)
            .forEach { tasks.remove(it.key, it.value) }
    }

    private fun isFresh(task: ProviderTask, now: Long): Boolean {
        if (!task.done) return true
        val ttl = if (task.hasLinks) TASK_TTL else EMPTY_TTL
        return now - task.finishedAt < ttl
    }

    /** The running or finished task for this provider and title, or a new one. */
    private fun taskFor(
        provider: ProviderInfoDto,
        usefulness: Usefulness,
        turn: Int,
        type: String,
        id: StremioId,
        info: TitleInfo,
        startAfter: List<ProviderTask>,
    ): ProviderTask {
        val fresh = ProviderTask(provider, usefulness, turn, clock(), stats.isFailing(provider.name), startAfter)
        return shared(TaskKey(type, id, provider.providerId), fresh) { runProvider(it, type, id, info) }
    }

    /** The running or finished task under [key], or else [fresh], started with [work]. */
    private fun shared(key: TaskKey, fresh: ProviderTask, work: suspend (ProviderTask) -> Unit): ProviderTask {
        val now = clock()
        val chosen = tasks.compute(key) { _, current -> if (current != null && isFresh(current, now)) current else fresh }!!
        if (chosen === fresh) {
            // Undispatched: the task takes a free search place right here, so the first ones go to
            // the providers that were started first.
            fresh.job = scope.launch(start = CoroutineStart.UNDISPATCHED) { work(fresh) }
        }
        return chosen
    }

    /**
     * Runs [block] with a client that can [take][SearchPlace.take] a search place and keeps it for
     * all its searches, for at most [gateHoldMs] and not for the details. A provider whose page is
     * already known never queues.
     */
    private suspend fun <T> withSearchPlace(turn: Int, queued: (Boolean) -> Unit = {}, block: suspend (SearchPlace) -> T): T = coroutineScope {
        val place = SearchPlace(this, turn, queued)
        try {
            block(place)
        } finally {
            place.release()
        }
    }

    private inner class SearchPlace(
        private val scope: CoroutineScope,
        private val turn: Int,
        /** Told true while waiting for the place, false once it is held. */
        private val queued: (Boolean) -> Unit,
    ) : EngineClient by client {
        private var timer: Job? = null
        private val held = AtomicBoolean(false)

        suspend fun take() {
            queued(true)
            searchGate.acquire(turn)
            queued(false)
            held.set(true)
            timer = scope.launch {
                delay(gateHoldMs)
                giveBack()
            }
        }

        override suspend fun details(providerId: String, url: String, timeoutMs: Long): DetailsDto {
            release()
            return client.details(providerId, url, timeoutMs)
        }

        fun release() {
            timer?.cancel()
            giveBack()
        }

        private fun giveBack() {
            if (held.compareAndSet(true, false)) searchGate.release()
        }
    }

    private suspend fun runProvider(task: ProviderTask, type: String, id: StremioId, info: TitleInfo) {
        val provider = task.provider
        if (task.startAfter.isNotEmpty()) {
            // Not worth a search place until the useful providers have had theirs (but do not wait for ever).
            withTimeoutOrNull(DORMANT_WAIT_MS) {
                while (task.startAfter.any { it.phase == Phase.SEARCH }) delay(POLL_MS)
            }
        }
        var found = false
        var recorded = false
        fun record(outcome: SearchOutcome) {
            if (!recorded) {
                recorded = true
                stats.record(provider.name, outcome)
            }
        }
        finishing(task, onFail = { record(SearchOutcome.FAIL) }) {
            val data = withSearchPlace(task.turn, { task.queued = it }) { place ->
                resolveData(place, provider.providerId, type, id, info, matches, place::take) {
                    // Having the title is not enough: what counts is whether links come of it.
                    if (it == SearchOutcome.HIT) found = true else record(it)
                }
            }
            if (data == null) {
                if (found) record(SearchOutcome.MISS)   // another film, or not this episode
                return@finishing
            }
            task.phase = Phase.LINKS
            task.lastActivityAt = clock()
            fetchLinks(task, data) { record(SearchOutcome.HIT) }
            if (!task.hasLinks) record(SearchOutcome.FAIL)
        }
    }

    /** Does a task's [work] within the time limit, logs what goes wrong and marks the task done whatever happens. */
    private suspend fun finishing(task: ProviderTask, onFail: () -> Unit = {}, work: suspend () -> Unit) {
        val provider = task.provider
        try {
            withTimeout(providerTimeoutMs) { work() }
        } catch (e: TimeoutCancellationException) {
            if (task.queued) {
                // Never asked: the line for the search places was too long, not the provider's fault.
                println("hless: ${provider.name} timed out waiting for a search place")
            } else {
                onFail()
                println("hless: ${provider.name} timed out")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onFail()
            val code = (e as? EngineException)?.code
            println("hless: ${provider.name} failed: ${e.javaClass.simpleName}${code?.let { " ($it)" }.orEmpty()}")
        } finally {
            task.finishedAt = clock()
            task.lastActivityAt = task.finishedAt
            task.phase = Phase.DONE
        }
    }

    /** Publishes every link the moment it is found, and again once it is probed. [onFirst]: the provider delivers. */
    private suspend fun fetchLinks(task: ProviderTask, data: String, onFirst: () -> Unit) = coroutineScope {
        val items = ArrayList<Item>()
        val subtitles = ArrayList<SubtitleDto>()
        fun publish() {
            task.result = ProviderResult(task.provider.ref(), items.sortedByDescending { it.link.quality }, subtitles.toList())
            task.lastActivityAt = clock()
        }
        val onSubtitle = { subtitle: SubtitleDto ->
            synchronized(items) {
                subtitles += subtitle
                if (items.isNotEmpty()) publish()
            }
        }
        try {
            linkGate.withPermit {
                client.linksAsFound(task.provider.providerId, data, onSubtitle) { link ->
                    val (index, newHoster) = synchronized(items) {
                        val new = items.none { it.link.source == link.source }
                        items += Item(link)
                        task.probing++
                        publish()
                        items.lastIndex to new
                    }
                    if (index == 0) onFirst()
                    if (newHoster) stats.noteHoster(link.source)
                    launch {
                        val item = probed(link)
                        synchronized(items) {
                            items[index] = item
                            task.probing--
                            publish()
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!task.hasLinks) throw e   // cut short: what was found still counts
        }
        task.phase = Phase.PROBE
    }

    /** The link with what a probe finds within [PROBE_BUDGET_MS], queueing included. */
    private suspend fun probed(link: StreamLinkDto) = Item(link, withTimeoutOrNull(PROBE_BUDGET_MS) { prober.probe(link) })

    /**
     * Waits for the providers that matter. Answers when
     *  1. every provider is done: complete; or
     *  2. every [relevant] provider is done and something was found (the dormant ones keep going
     *     for the next request); with nothing found, the dormant ones are waited for as in 3; or
     *  3. the deadline passed; or
     *  4. the minimum wait passed, at least one provider has links, no provider that
     *     usually delivers is still working, none that already found the title is
     *     still fetching its links (one that keeps failing does not count, nor one that
     *     already has probed links to show), and nothing has happened for the quiet period.
     * Returns whether every provider is done.
     */
    private suspend fun settle(wanted: List<ProviderTask>, relevant: List<ProviderTask>, started: Long, deadlineMs: Long): Boolean {
        while (true) {
            if (wanted.all { it.done }) return true
            val found = wanted.any { it.hasLinks }
            // Only with something to show: an empty answer waits for the dormant ones too (deadline rules below).
            if (found && relevant.all { it.done }) return false
            val now = clock()
            val elapsed = now - started
            // An empty answer helps nobody: past the deadline, keep waiting a while for the first link.
            if (elapsed >= deadlineMs + if (found) 0L else emptyWaitMs) return false
            val likelyWorking = relevant.any { it.usefulness == Usefulness.LIKELY && !it.done && !it.showable }
            val fetching = relevant.any { it.matched && !it.failing && !it.showable }
            if (!likelyWorking && !fetching && elapsed >= minWaitMs && relevant.any { it.hasLinks } &&
                now - relevant.maxOf { it.lastActivityAt } >= quietMs
            ) return false
            delay(POLL_MS)
        }
    }

    /** Provider names and phases of the tasks that did not finish, for the log; at most eight, matched ones first. */
    private fun stillWorking(wanted: List<ProviderTask>): String {
        val running = wanted.filter { !it.done }.sortedByDescending { it.matched }
        val shown = running.take(8).joinToString(",") { "${it.provider.name}:${it.phase.name.lowercase()}${it.usefulness.name.first()}" }
        return if (running.size > 8) "$shown,+${running.size - 8}" else shown
    }

    private fun ProviderInfoDto.ref() = ProviderRef(name, providerId, language)

    private fun titleLine(info: TitleInfo, id: StremioId): String {
        val name = info.names.first()
        return when {
            id.episode != null -> "$name ${episodeTag(id.season, id.episode)}"
            info.year != null -> "$name (${info.year})"
            else -> name
        }
    }

    private fun episodeTag(season: Int?, episode: Int): String =
        if (season != null) String.format(Locale.ROOT, "S%02dE%02d", season, episode)
        else String.format(Locale.ROOT, "E%02d", episode)

    companion object {
        private const val TASK_TTL = 5 * 60_000L
        private const val EMPTY_TTL = 30_000L
        private const val PROBE_BUDGET_MS = 4_000L
        private const val MAX_TITLES = 10
        private const val MAX_TASKS = 1_000
        private const val POLL_MS = 100L
        private const val SEARCH_GATE = 6
        private const val DORMANT_WAIT_MS = 25_000L
    }
}
