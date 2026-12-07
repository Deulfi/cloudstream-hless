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

    private fun answers(solverReply: String): Pair<Map<String, String>, Int> = runBlocking {
        val solves = AtomicInteger()
        val threads = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/v1") { exchange ->
                solves.incrementAndGet()
                Thread.sleep(300)
                val body = solverReply.toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        val answered = ConcurrentHashMap<String, String>()
        val ids = listOf("1", "2", "3")
        val client = object : EngineClient by unused {
            override suspend fun pendingSolves(waitMs: Long): List<SolvePendingDto> {
                delay(20)
                return ids.filterNot(answered::containsKey).map { SolvePendingDto(taskId = it, targetUrl = "https://shared-solve.example/$it", ageMs = 50, userAgent = "ua") }
            }
            override suspend fun completeSolve(taskId: String, targetUrl: String, cookies: String) {
                answered[taskId] = cookies
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            SolverLoop(client, "http://127.0.0.1:${server.address.port}", timeoutMs = 5_000, maxConcurrent = 3, cooldownMs = 60_000).start(scope)
            withTimeout(10_000) { while (answered.size < 3) delay(20) }
            answered.toMap() to solves.get()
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
    fun `a failed solve is not repeated for the tasks that waited for it`() {
        val (answered, solves) = answers("""{"status":"error","message":"no"}""")
        assertEquals(setOf("hless-giveup=1"), answered.values.toSet())
        assertEquals(1, solves)
    }
}
