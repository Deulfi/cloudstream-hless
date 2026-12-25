package com.lagradost.hless

import com.lagradost.macos.models.PluginDto
import com.lagradost.macos.models.RepoPluginDto
import com.lagradost.macos.models.RepositoryDto
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.io.path.createTempFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
    fun `a new version has the extensions translated again, the same one keeps the translations`() {
        val home = createTempDirectory("hless-bootstrap").toFile()
        val translation = File(home, "cache/plugins/a.jar").apply { parentFile.mkdirs() }
        fun keptAt(version: String): Boolean {
            translation.writeText("translated")
            dropOldTranslations(home, version)
            return translation.exists()
        }
        // The first is an update from a version that did not write down its own.
        assertEquals(listOf(false, true, false, true), listOf("1", "1", "2", "2").map(::keptAt))
    }

    @Test
    fun `a data folder that cannot be written does not stop the start`() {
        dropOldTranslations(createTempFile("hless-bootstrap").toFile(), "1")
    }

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
        private val autoUpdateFails: Boolean = false,
        /** The repositories that cannot be loaded, and how often. */
        private val unreachable: MutableMap<String, Int> = mutableMapOf(),
        /** How many installs fail before one works. */
        private var failingInstalls: Int = 0,
    ) : EngineClient by unusedEngine {
        val calls = mutableListOf<String>()
        var installedFrom: String? = null

        override suspend fun plugins() = emptyList<PluginDto>()
        override suspend fun syncRepo(url: String): RepositoryDto {
            val left = unreachable[url] ?: 0
            if (left > 0) {
                unreachable[url] = left - 1
                throw EngineException(502, "download_failed", "no network")
            }
            return RepositoryDto(name = "r", url = resolvesTo ?: url, status = "ok")
        }
        override suspend fun consent(url: String) {
            calls += "consent"
        }
        override suspend fun repoPlugins(url: String) = if (url == (resolvesTo ?: url)) catalog else emptyList()
        override suspend fun install(repoUrl: String, internalName: String) {
            calls += "install:$internalName"
            installedFrom = repoUrl
            fail?.let { throw it }
            if (failingInstalls-- > 0) throw EngineException(502, "download_failed", "no network")
            if (consentFirst && "consent" !in calls) throw EngineException(403, "consent_required", "consent first")
        }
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
        val client = FakeClient(autoUpdateFails = true)
        bootstrap(client, autoUpdate = true)   // must not throw
        assertEquals(listOf("autoUpdate:true"), client.calls)
    }

    @Test
    fun `a repository that cannot be loaded is tried again until it can, the others are not`() = runBlocking {
        val client = FakeClient(catalog = listOf(plugin("a")), unreachable = mutableMapOf("https://two" to 2))
        bootstrap(client, autoUpdate = true, repos = listOf("https://one", "https://two"), retryMs = 1)
        assertEquals(listOf("autoUpdate:true", "install:a", "install:a"), client.calls)
        assertEquals("https://two", client.installedFrom)
    }

    @Test
    fun `an extension that could not be installed is tried again`() = runBlocking {
        val client = FakeClient(catalog = listOf(plugin("a"), plugin("b", installed = true)), failingInstalls = 2)
        bootstrap(client, autoUpdate = true, repos = listOf("https://one"), retryMs = 1)
        assertEquals(listOf("autoUpdate:true", "install:a", "install:a", "install:a"), client.calls)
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
    }

    @Test
    fun `other install errors do not grant consent`() = runBlocking {
        val client = FakeClient(fail = EngineException(500, "boom", "x"))
        assertFailsWith<EngineException> { installWithConsent(client, "https://example.org/repo", "a") }
        assertEquals(listOf("install:a"), client.calls)
    }
}
