package com.lagradost.hless

import com.lagradost.macos.models.SolvePendingDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Remembers hosts the solver could not solve, so a doomed host does not keep
 * the solver busy (a failed attempt takes about a minute) while solvable hosts
 * wait behind it. Each failure in a row doubles the pause, up to two hours.
 */
class HostCooldown(private val cooldownMs: Long, private val clock: () -> Long = System::currentTimeMillis) {
    private val until = ConcurrentHashMap<String, Long>()
    private val pauses = ConcurrentHashMap<String, Long>()

    /** Returns how long [host] is left alone now. */
    fun failed(host: String): Long {
        val pause = pauses.merge(host, cooldownMs) { last, _ -> minOf(last * 2, maxOf(cooldownMs, MAX_PAUSE_MS)) }!!
        until[host] = clock() + pause
        return pause
    }

    fun solved(host: String) {
        until.remove(host)
        pauses.remove(host)
    }

    fun cooling(host: String): Boolean {
        val end = until[host] ?: return false
        if (clock() >= end) {
            until.remove(host, end)
            return false
        }
        return true
    }

    private companion object {
        const val MAX_PAUSE_MS = 2 * 60 * 60_000L
    }
}

private val COOKIE_NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

/**
 * The `Cookie` header for the engine, from the cookies the solver returns. The solver's browser
 * returns every cookie it holds (third-party ones too), and the engine refuses a header with a
 * name or value it cannot use or longer than 4096 characters, so only the cookies that belong to
 * [host] and are well-formed go in, in the order given, until the header is as long as it may be.
 * Null when nothing is left.
 */
internal fun solutionCookieHeader(host: String, cookies: JsonArray, maxLength: Int = 3_800): String? {
    val parts = ArrayList<String>()
    var length = 0
    for (cookie in cookies) {
        val c = cookie as? JsonObject ?: continue
        val name = c.text("name") ?: continue
        val value = c.text("value") ?: continue
        val domain = c.text("domain")?.trimStart('.')?.lowercase()
        if (!domain.isNullOrEmpty() && host != domain && !host.endsWith(".$domain")) continue
        if (!COOKIE_NAME.matches(name) || value.any { it.code !in 32..126 || it == ';' }) continue
        val part = "$name=$value"
        if (length + part.length + 2 > maxLength) continue
        parts += part
        length += part.length + 2
    }
    return parts.joinToString("; ").ifEmpty { null }
}

/** What came of asking the solver. */
internal sealed class SolverAnswer {
    class Solved(val cookieHeader: String, val userAgent: String?) : SolverAnswer()
    /** [refused]: the solver tried, and the site did not let it through. Otherwise the solver or the engine is at fault. */
    class Failed(val why: String, val refused: Boolean) : SolverAnswer()
}

/**
 * Reads a FlareSolverr-style answer. Never throws: a field of the wrong type counts
 * as missing, so a solver that answers in another shape is a refusal, not a crash.
 */
internal fun readSolverAnswer(host: String, status: Int, body: String): SolverAnswer {
    val root = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
        ?: return SolverAnswer.Failed("bad solver response (HTTP $status)", refused = false)
    if (root.text("status") != "ok") {
        return SolverAnswer.Failed("message=${root.text("message") ?: root.text("detail")}", refused = true)
    }
    val solution = root.obj("solution")
    val cookieHeader = (solution?.get("cookies") as? JsonArray)?.let { solutionCookieHeader(host, it) }
        ?: return SolverAnswer.Failed("no cookies in solution", refused = true)
    return SolverAnswer.Solved(cookieHeader, solution.text("userAgent"))
}

/**
 * Feeds parked Cloudflare challenge tasks to a FlareSolverr-compatible
 * service. Each task is handled once, and tasks of one site that are
 * parked while it is being solved share the answer. The solver, this container
 * and MediaFlow must leave through the same public IP or the clearance
 * cookie is useless.
 *
 * - Concurrency follows the solver: [maxConcurrent] if positive, else the
 *   `workers` its `/health` reports, else 2.
 * - A host that failed is left alone for [cooldownMs], longer with each failure
 *   in a row (its tasks expire in the engine by themselves).
 * - The HTTP call is bounded by the solver's own `maxTimeout` plus a margin.
 * - Only the host of a task is logged, never its URL.
 */
class SolverLoop(
    private val client: EngineClient,
    private val solverUrl: String,
    private val timeoutMs: Long = Config.solverTimeoutMs,
    private val maxConcurrent: Int = Config.solverConcurrency,
    private val cooldownMs: Long = Config.solverCooldownMs,
) {
    private val handled: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val cooldown = HostCooldown(cooldownMs)

    /** The last solve of one site (and user agent, which a clearance belongs to); null when it failed. */
    private class Site {
        val lock = Mutex()
        var solvedAt = 0L
        var solution: SolverAnswer.Solved? = null
    }

    private val sites = ConcurrentHashMap<String, Site>()
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(timeoutMs + 20_000, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs + 25_000, TimeUnit.MILLISECONDS)
        // Each request starts a browser in the solver, so never send one twice: OkHttp re-sends after a 408
        // (Byparr's "ran out of time") or a dropped connection. A new connection per call is never stale.
        .retryOnConnectionFailure(false)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .dispatcher(dispatcher(total = 64, perHost = 64))
        .build()

    fun start(scope: CoroutineScope) {
        scope.launch {
            loop(scope, Semaphore(concurrency()))
        }
    }

    private suspend fun concurrency(): Int {
        if (maxConcurrent > 0) return maxConcurrent
        val health = Request.Builder().url("$solverUrl/health").build()
        val workers = runCatching {
            http.newCall(health).await { Json.parseToJsonElement(it.body.string()).jsonObject["workers"]?.jsonPrimitive?.int }
        }.getOrNull()
        return (workers ?: 2).coerceIn(1, 4)
    }

    private suspend fun loop(scope: CoroutineScope, permits: Semaphore) {
        while (true) {
            val tasks = try {
                client.pendingSolves(25_000)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("hless: solve.poll_failed: ${e.javaClass.simpleName}")
                delay(5_000)
                continue
            }
            // Forget tasks the engine no longer lists; each id is handled once.
            handled.retainAll(tasks.map { it.taskId }.toSet())
            if (sites.size > MAX_SITES) sites.clear()
            var started = 0
            for (task in tasks) {
                if (!handled.add(task.taskId)) continue
                val host = hostOf(task.targetUrl) ?: "?"
                // A challenge is parked at this site: its providers wait for it in the engine (up to a
                // minute and a half each, holding one of its few search places). Do not start more
                // of them while it is dealt with. See BlockedHosts.
                BlockedHosts.blockAtLeast(host, SOLVING_HOLD_MS)
                if (cooldown.cooling(host)) {
                    println("hless: solve.skipped host=$host (failed recently)")
                    scope.launch { answer(task, GIVE_UP_COOKIE) }
                    continue
                }
                started++
                val parkedAt = System.currentTimeMillis() - task.ageMs
                scope.launch {
                    // One solve per site: the tasks that were waiting meanwhile get the same answer.
                    val site = sites.computeIfAbsent("$host|${task.userAgent}") { Site() }
                    site.lock.withLock {
                        if (site.solvedAt < parkedAt) permits.withPermit {
                            site.solution = solve(task, host)
                            site.solvedAt = System.currentTimeMillis()
                        } else {
                            answer(task, site.solution?.cookieHeader ?: GIVE_UP_COOKIE, site.solution?.userAgent)
                        }
                    }
                }
            }
            // The engine answers at once while any task is pending, also one we are
            // already solving or skipped; do not spin on it.
            if (started == 0) delay(IDLE_POLL_MS)
        }
    }

    /** The clearance, or null when there is none; the engine has been told either way. */
    private suspend fun solve(task: SolvePendingDto, host: String): SolverAnswer.Solved? {
        println("hless: solve.started host=$host")
        val askedAt = System.currentTimeMillis()
        val failure = when (val solved = ask(task, host)) {
            is SolverAnswer.Failed -> solved
            is SolverAnswer.Solved -> {
                if (answer(task, solved.cookieHeader, solved.userAgent)) {
                    println("hless: solve.completed host=$host")
                    if (task.userAgent != null && solved.userAgent != null && solved.userAgent != task.userAgent) {
                        println("hless: solve.own_browser host=$host the solver presented its own browser; requests to this site present it too")
                    }
                    cooldown.solved(host)
                    BlockedHosts.unblock(host)
                    return solved
                }
                SolverAnswer.Failed("the engine did not take the cookies", refused = false)
            }
        }
        println("hless: solve.failed host=$host ${failure.why}")
        // No answer within the time limit counts as a refusal too: the solver got stuck on this site.
        val refused = failure.refused || System.currentTimeMillis() - askedAt >= timeoutMs
        // A challenge nobody solves holds one of the engine's few search places for a minute and a
        // half, so the site's providers are not asked again at once, even if only the solver is down.
        BlockedHosts.block(host, if (refused) cooldown.failed(host) else minOf(cooldownMs, SOLVER_DOWN_MS))
        answer(task, GIVE_UP_COOKIE)
        return null
    }

    private suspend fun ask(task: SolvePendingDto, host: String): SolverAnswer {
        val body = buildJsonObject {
            put("cmd", "request.get")
            put("url", task.targetUrl)
            put("maxTimeout", timeoutMs)
            if (task.userAgent != null) put("userAgent", task.userAgent)
        }
        val request = Request.Builder().url("$solverUrl/v1").post(body.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
        return try {
            http.newCall(request).await { readSolverAnswer(host, it.code, it.body.string()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SolverAnswer.Failed("solver unreachable or timed out: ${e.javaClass.simpleName}", refused = false)
        }
    }

    /**
     * Lets the engine go on with these cookies; false when it does not take them. It takes nothing
     * but cookies, so [GIVE_UP_COOKIE] is how it stops waiting: it retries the request, finds the
     * challenge still there, and parks nothing from that site for ten minutes. The provider then
     * fails at once instead of after 90 seconds.
     */
    private suspend fun answer(task: SolvePendingDto, cookies: String, agent: String? = null): Boolean = try {
        client.completeSolve(task.taskId, task.targetUrl, cookies, agent)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false // it may have stopped waiting already
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_SITES = 200
        private const val IDLE_POLL_MS = 750L
        private const val SOLVING_HOLD_MS = 120_000L
        private const val SOLVER_DOWN_MS = 120_000L
        private const val GIVE_UP_COOKIE = "hless-giveup=1"
    }
}
