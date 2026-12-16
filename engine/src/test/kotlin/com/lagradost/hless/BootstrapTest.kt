package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.HealthDto
import com.lagradost.macos.models.HomePageDto
import com.lagradost.macos.models.LinksResponseDto
import com.lagradost.macos.models.PluginDto
import com.lagradost.macos.models.ProviderInfoDto
import com.lagradost.macos.models.RepoPluginDto
import com.lagradost.macos.models.RepositoryDto
import com.lagradost.macos.models.SearchResultDto
import com.lagradost.macos.models.SolvePendingDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
class BootstrapTest {
    private fun plugin(internalName: String, installed: Boolean = false) =
        RepoPluginDto(
            id = internalName,
            name = internalName,
            internalName = internalName,
            url = "https://example.org/$internalName.cs3",
            repositoryUrl = "https://example.org/repo",
            installationId = if (installed) "inst" else null,
        )

    @Test
    fun `star selects all`() {
        assertEquals(listOf("a", "b"), choosePlugins(listOf(plugin("a"), plugin("b")), listOf("*")).map { it.internalName })
    }

    @Test
    fun `names match case-insensitively`() {
        assertEquals(listOf("MyPlugin"), choosePlugins(listOf(plugin("MyPlugin"), plugin("Other")), listOf("myplugin")).map { it.internalName })
    }

    @Test
    fun `unknown names select nothing`() {
        assertEquals(emptyList(), choosePlugins(listOf(plugin("a")), listOf("z")))
    }

    private class FakeClient(
        private val catalog: List<RepoPluginDto> = emptyList(),
        private val consentFirst: Boolean = false,
        private val fail: EngineException? = null,
        /** The address the engine stores a repository under, when it is not the one given. */
        private val resolvesTo: String? = null,
    ) : EngineClient {
        val calls = mutableListOf<String>()
        var consented = false
        var installedFrom: String? = null

        override suspend fun health(): HealthDto = HealthDto(uptimeMs = 0, providersLoaded = 0)
        override suspend fun awaitReady(timeoutMs: Long) {}
        override suspend fun providers(timeoutMs: Long): List<ProviderInfoDto> = emptyList()
        override suspend fun search(providerId: String, query: String, timeoutMs: Long): List<SearchResultDto> = emptyList()
        override suspend fun details(providerId: String, url: String, timeoutMs: Long) =
            DetailsDto(provider = "p", url = url, name = "n", type = "movie")
        override suspend fun home(providerId: String, page: Int, timeoutMs: Long) =
            HomePageDto(provider = "p", page = page)
        override suspend fun links(providerId: String, data: String, budgetMs: Long) =
            LinksResponseDto(provider = "p")
        override suspend fun repos(timeoutMs: Long): List<RepositoryDto> = emptyList()
        override suspend fun syncRepo(url: String, installAll: Boolean, timeoutMs: Long) =
            RepositoryDto(name = "r", url = resolvesTo ?: url, status = "ok")
        override suspend fun consent(url: String, timeoutMs: Long) {
            calls += "consent"
            consented = true
        }
        override suspend fun repoPlugins(url: String, timeoutMs: Long) = if (url == (resolvesTo ?: url)) catalog else emptyList()
        override suspend fun install(repoUrl: String, internalName: String, timeoutMs: Long): PluginDto {
            calls += "install:$internalName"
            installedFrom = repoUrl
            fail?.let { throw it }
            if (consentFirst && !consented) throw EngineException(403, "consent_required", "consent first")
            return PluginDto(id = internalName, name = internalName, internalName = internalName)
        }
        override suspend fun plugins(timeoutMs: Long): List<PluginDto> = emptyList()

        override suspend fun pendingSolves(waitMs: Long): List<SolvePendingDto> = emptyList()

        override suspend fun completeSolve(taskId: String, targetUrl: String, cookies: String, userAgent: String?) {}

        var autoUpdateFails = false
        override suspend fun setAutoUpdate(enabled: Boolean) {
            calls += "autoUpdate:$enabled"
            if (autoUpdateFails) throw EngineException(500, null, "boom")
        }
    }

    @Test
    fun `bootstrap turns extension updates on, because the engine ships with them off`() = runBlocking {
        val client = FakeClient()
        bootstrap(client, autoUpdate = true)
        assertEquals(listOf("autoUpdate:true"), client.calls.take(1))
    }

    @Test
    fun `with updates switched off, bootstrap turns them off in the engine too`() = runBlocking {
        val client = FakeClient()
        bootstrap(client, autoUpdate = false)
        assertEquals(listOf("autoUpdate:false"), client.calls.take(1))
    }

    @Test
    fun `bootstrap goes on when turning updates on fails`() = runBlocking {
        val client = FakeClient().also { it.autoUpdateFails = true }
        bootstrap(client, autoUpdate = true)   // must not throw
        assertEquals(listOf("autoUpdate:true"), client.calls)
    }

    @Test
    fun `a short code or link installs from the address it resolves to`() = runBlocking {
        val client = FakeClient(catalog = listOf(plugin("a")), resolvesTo = "https://example.org/repo.json")
        syncAndInstall(client, "cloudstreamrepo://example.org/repo.json")
        assertEquals(listOf("install:a"), client.calls)
        assertEquals("https://example.org/repo.json", client.installedFrom)
    }

    @Test
    fun `install grants consent when the engine requires it`() = runBlocking {
        val client = FakeClient(consentFirst = true)
        installWithConsent(client, "https://example.org/repo", "a")
        assertEquals(listOf("install:a", "consent", "install:a"), client.calls)
        assertTrue(client.consented)
    }

    @Test
    fun `other install errors do not grant consent`() = runBlocking {
        val client = FakeClient(fail = EngineException(500, "boom", "x"))
        assertFailsWith<EngineException> { installWithConsent(client, "https://example.org/repo", "a") }
        assertFalse(client.consented)
    }
}
