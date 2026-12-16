package com.lagradost.hless

import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.macos.LinkIntake
import com.lagradost.macos.RepositoryTransport
import com.lagradost.macos.RepositoryTransportTest
import com.lagradost.macos.SolveBridge
import com.lagradost.macos.SolveInterceptor
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.OkHttp
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Hless sets [SolveBridge.solverAgent] to null: a challenge is solved as the request's own agent, which the request keeps. */
class OwnAgentTest {
    private val threads = Executors.newCachedThreadPool()
    private val seen = CopyOnWriteArrayList<String>()
    private lateinit var server: HttpsServer
    private val site get() = "https://localhost:${server.address.port}/page"

    @BeforeTest fun before() {
        SolveBridge.solverAgent = null
        // Like Cloudflare, this site takes a clearance only from the agent that earned it.
        server = HttpsServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(RepositoryTransportTest.tls.first)
            executor = threads
            createContext("/page") { exchange ->
                val agent = exchange.requestHeaders.getFirst("User-Agent")
                seen += agent
                val cleared = exchange.requestHeaders.getFirst("Cookie") == "cf_clearance=$agent"
                val body = (if (cleared) "real content" else "cf_chl_opt").toByteArray()
                if (!cleared) exchange.responseHeaders.add("Server", "cloudflare")
                exchange.sendResponseHeaders(if (cleared) 200 else 503, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
    }

    @AfterTest fun after() {
        SolveBridge.solverAgent = SolveBridge.SOLVER_USER_AGENT
        SolveBridge.clearCachedCookies()
        server.stop(0)
        threads.shutdownNow()
    }

    private fun client(interceptor: Interceptor) = OkHttpClient.Builder()
        .sslSocketFactory(RepositoryTransportTest.tls.first.socketFactory, RepositoryTransportTest.tls.second)
        .addInterceptor(interceptor).build()

    private fun OkHttpClient.get(agent: String?): Int = newCall(
        Request.Builder().url(site).apply { agent?.let { header("User-Agent", it) } }.build(),
    ).execute().use { it.code }

    /**
     * Waits for [count] parked challenges, gives each a clearance for the agent it asks for, or for the
     * solver's own browser when it [presents] one (as Byparr does), and returns the agents asked for.
     */
    private suspend fun solve(count: Int, presents: String? = null): Set<String?> = withTimeout(10_000) {
        fun parked() = SolveBridge.listPending().filter { it.targetUrl == site }
        while (parked().size < count) delay(20)
        parked().onEach { SolveBridge.complete(it.taskId, it.targetUrl, "cf_clearance=${presents ?: it.userAgent}", presents) }.map { it.userAgent }.toSet()
    }

    @Test fun `the solve, the retry and later requests use the request's own agent`() = runBlocking<Unit> {
        val killer = CloudflareKiller()
        for (interceptor in listOf(SolveInterceptor(), killer)) {
            SolveBridge.clearCachedCookies()
            seen.clear()
            val client = client(interceptor)
            val first = async(Dispatchers.IO) { client.get("Phone/1") }
            assertEquals(setOf<String?>("Phone/1"), solve(1))
            assertEquals(200, first.await())
            assertEquals(200, client.get("Phone/1"), "the cached clearance still holds")
            assertEquals(List(3) { "Phone/1" }, seen.toList(), "challenged, retried, and with the cached clearance")
        }

        // What an extension passes on to the player.
        assertEquals("cf_clearance=Phone/1", killer.getCookieHeaders(site)["Cookie"])
        assertNull(killer.getCookieHeaders(site)["User-Agent"])
        WebViewResolver.webViewUserAgent = "WebView/1"
        try {
            assertEquals("WebView/1", killer.getCookieHeaders(site)["User-Agent"])
        } finally {
            WebViewResolver.webViewUserAgent = null
        }
    }

    @Test fun `different agents on one site share neither a solve nor a clearance`() = runBlocking<Unit> {
        val client = client(SolveInterceptor())
        val together = listOf("Phone/1", "Desktop/1").map { async(Dispatchers.IO) { client.get(it) } }
        assertEquals(setOf<String?>("Phone/1", "Desktop/1"), solve(2))
        assertEquals(listOf(200, 200), together.awaitAll())

        // Later, with another agent's clearance in the cache; OkHttp names itself when the request does not.
        val later = async(Dispatchers.IO) { client.get(null) }
        assertEquals(setOf<String?>("okhttp/${OkHttp.VERSION}"), solve(1))
        assertEquals(200, later.await())
    }

    @Test fun `when the solver presents its own browser, the retry and later requests to the site send that one`() = runBlocking<Unit> {
        val killer = CloudflareKiller()
        for (interceptor in listOf(SolveInterceptor(), killer)) {
            SolveBridge.clearCachedCookies()
            seen.clear()
            val client = client(interceptor)
            val first = async(Dispatchers.IO) { client.get("Phone/1") }
            assertEquals(setOf<String?>("Phone/1"), solve(1, presents = "Firefox/1"))
            assertEquals(200, first.await())
            assertEquals(200, client.get("Phone/1"), "the cached clearance still holds")
            assertEquals(listOf("Phone/1", "Firefox/1", "Firefox/1"), seen.toList(), "challenged, retried, and with the cached clearance")
        }
        assertEquals("Firefox/1", killer.getCookieHeaders(site)["User-Agent"], "what an extension passes on to the player")
    }

    @Test fun `the solver's own browser holds until it presents the asked one again`() = runBlocking<Unit> {
        val url = "https://own-browser.example/a"
        fun solved(asked: String, presented: String?) =
            assertTrue(SolveBridge.complete(SolveBridge.newTask(url, userAgent = asked).taskId, url, "cf_clearance=1", presented))
        solved(asked = "Phone/1", presented = "Firefox/1")
        assertEquals("Firefox/1", SolveBridge.agentFor(url))
        val link = assertNotNull(LinkIntake().link(newExtractorLink("Src", "Name", "https://own-browser.example/v.mp4") { headers = mapOf("User-Agent" to "Phone/1") }))
        assertEquals("Firefox/1", link.headers["User-Agent"], "a link that gets the clearance gets that browser too")
        solved(asked = "Firefox/1", presented = "Firefox/1")
        assertEquals("Firefox/1", SolveBridge.agentFor(url), "asked as that browser, as requests to the site now are")
        solved(asked = "Phone/1", presented = "Phone/1")
        assertNull(SolveBridge.agentFor(url), "it presents the asked browser again")
        solved(asked = "Phone/1", presented = "Firefox/1\r\nX-Other: 1")
        assertNull(SolveBridge.agentFor(url), "a name no request could send counts as none")
    }

    @Test fun `a stream on a cleared site keeps its own agent`() = runBlocking<Unit> {
        SolveBridge.applySolvedCookies("https://cleared.example/", "cf_clearance=ok")
        suspend fun headers(own: Map<String, String>) =
            assertNotNull(LinkIntake().link(newExtractorLink("Src", "Name", "https://cleared.example/v.mp4") { headers = own })).headers
        assertEquals(mapOf("User-Agent" to "Phone/1", "Cookie" to "cf_clearance=ok"), headers(mapOf("User-Agent" to "Phone/1")))
        assertEquals("cf_clearance=ok", headers(emptyMap())["Cookie"])
        assertNotEquals(SolveBridge.SOLVER_USER_AGENT, headers(emptyMap())["User-Agent"])
    }

    @Test fun `a repository download with a clearance keeps its own agent`() = runBlocking<Unit> {
        SolveBridge.applySolvedCookies(site, "cf_clearance=CloudStream-macOS/1")
        RepositoryTransport(client { it.proceed(it.request()) }) { it.isLoopbackAddress }.use {
            assertEquals("real content", it.fetch(site, 100).bytes.decodeToString())
        }
    }
}
