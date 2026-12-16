package com.lagradost.hless

import com.lagradost.macos.models.SolvePendingDto
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class SolverLoopSharedTest {
    private val unused = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(EngineClient::class.java)) { _, method, _ ->
        error("not used: ${method.name}")
    } as EngineClient

    /** Three tasks at once, and [later] ones when those are answered. A null [solverReply]: it hangs up past its own time limit. */
    private fun answers(solverReply: String?, later: List<String> = emptyList(), status: Int = 200): Triple<Map<String, String>, Int, List<String?>> = runBlocking {
        val solves = AtomicInteger()
        val agents = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val threads = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/v1") { exchange ->
                solves.incrementAndGet()
                Thread.sleep(300)
                val body = solverReply?.toByteArray() ?: return@createContext exchange.close()
                exchange.sendResponseHeaders(status, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        val answered = ConcurrentHashMap<String, String>()
        val ids = listOf("1", "2", "3")
        val client = object : EngineClient by unused {
            override suspend fun pendingSolves(waitMs: Long): List<SolvePendingDto> {
                delay(20)
                val (open, age) = if (answered.size < ids.size) ids to 50L else later to 0L
                return open.filterNot(answered::containsKey).map { SolvePendingDto(taskId = it, targetUrl = "https://shared-solve.example/$it", ageMs = age, userAgent = "ua") }
            }
            override suspend fun completeSolve(taskId: String, targetUrl: String, cookies: String, userAgent: String?) {
                agents += userAgent
                answered[taskId] = cookies
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            SolverLoop(client, "http://127.0.0.1:${server.address.port}", timeoutMs = 200, maxConcurrent = 3, cooldownMs = 60_000).start(scope)
            withTimeout(10_000) { while (answered.size < ids.size + later.size) delay(20) }
            Triple(answered.toMap(), solves.get(), agents.toList())
        } finally {
            scope.cancel()
            server.stop(0)
            threads.shutdownNow()
            BlockedHosts.clear()
        }
    }

    @Test
    fun `challenges of one site share one solve`() {
        val (answered, solves) = answers("""{"status":"ok","solution":{"cookies":[{"name":"cf_clearance","value":"v"}],"userAgent":"ua"}}""")
        assertEquals(setOf("cf_clearance=v"), answered.values.toSet())
        assertEquals(1, solves)
    }

    @Test
    fun `the browser the solver presented goes back with every answer`() {
        val (answered, solves, agents) = answers("""{"status":"ok","solution":{"cookies":[{"name":"cf_clearance","value":"v"}],"userAgent":"Firefox/1"}}""")
        assertEquals(setOf("cf_clearance=v"), answered.values.toSet())
        assertEquals(1, solves)
        assertEquals(List(3) { "Firefox/1" }, agents)
    }

    @Test
    fun `a failed solve is not repeated for the tasks that waited for it`() {
        val (answered, solves) = answers("""{"status":"error","message":"no"}""")
        assertEquals(setOf("hless-giveup=1"), answered.values.toSet())
        assertEquals(1, solves)
    }

    @Test
    fun `a solver that ran out of time is not sent the same request again`() {
        // Byparr's answer when it cannot get past a check in time.
        val (answered, solves) = answers("""{"detail":"Timed out while loading the page or solving the challenge"}""", status = 408)
        assertEquals(setOf("hless-giveup=1"), answered.values.toSet())
        assertEquals(1, solves)
    }

    @Test
    fun `a site the solver hangs on is not sent to it again right away`() {
        val (answered, solves) = answers(solverReply = null, later = listOf("4"))
        assertEquals(setOf("hless-giveup=1"), answered.values.toSet())
        assertEquals(1, solves)
    }
}
