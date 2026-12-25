package com.lagradost.hless

import com.lagradost.macos.CloudDirs
import com.lagradost.macos.models.RepoPluginDto
import kotlinx.coroutines.delay
import java.io.File

/**
 * Lets the engine translate all installed extensions (Android to Java code) again after an update of
 * hless; call it before the engine starts. The engine keeps a translation until its own marker
 * changes, which an update of dex2jar alone does not do: extensions kept the errors of dex2jar 2.4.38
 * for good, and Huhu found nothing.
 */
internal fun dropOldTranslations(home: File = CloudDirs.home, version: String = ADDON_VERSION) {
    val madeBy = File(home, "hless/translated-by")
    if (runCatching { madeBy.readText() }.getOrNull() == version) return
    val old = File(home, "cache/plugins").listFiles { file -> file.isFile }.orEmpty()
    if (old.count { !it.delete() } > 0) return // tried again at the next start
    runCatching {
        madeBy.parentFile.mkdirs()
        madeBy.writeText(version)
    }
}

/** The longest wait before a repository that failed, wholly or in part, is tried again. */
private const val MAX_RETRY_MS = 3_600_000L

/**
 * Syncs the configured repositories and installs the configured plugins, so
 * the container needs no manual API calls. One repository or plugin failing must
 * not stop the others; the repository is tried again until all of it is installed,
 * as on a first start without internet. Nothing is ever uninstalled here.
 */
suspend fun bootstrap(
    client: EngineClient,
    autoUpdate: Boolean = Config.extensionUpdates,
    repos: List<String> = Config.repos,
    /** The first wait before another try; each further one is twice as long. */
    retryMs: Long = 60_000,
) {
    // Installed extensions only get their fixes when the engine updates them itself
    // (on every repository sync, and every 6 hours); it ships with that off. Set every
    // start, so turning HLESS_EXTENSION_UPDATES off also stops updates turned on before.
    try {
        client.setAutoUpdate(autoUpdate)
    } catch (e: Exception) {
        println("hless: could not set extension updates: ${e.javaClass.simpleName}")
    }
    if (repos.isEmpty()) {
        println("hless: no repositories configured")
        return
    }
    var missing = syncAll(client, repos)
    logPlugins(client)
    var wait = retryMs
    while (missing.isNotEmpty()) {
        println("hless: ${missing.size} of ${repos.size} repositories not fully installed, next try in ${wait / 60_000} min")
        delay(wait)
        wait = minOf(wait * 2, MAX_RETRY_MS)
        missing = syncAll(client, missing)
    }
}

/** Returns the repositories to try again. */
private suspend fun syncAll(client: EngineClient, repos: List<String>): List<String> = repos.filterIndexed { index, url ->
    if (index > 0) delay(2_000) // /repos/sync allows about one call every 2 s
    !syncAndInstall(client, url)
}

/** Returns whether the repository could be loaded and every chosen plugin of it is installed. */
internal suspend fun syncAndInstall(client: EngineClient, address: String): Boolean {
    // The engine knows a repository only by its resolved URL, not by the short code or link that led there.
    val url = try {
        client.syncRepo(address).url
    } catch (e: Exception) {
        println("hless: repo $address failed: ${e.message}")
        return false
    }
    val catalog = try {
        client.repoPlugins(url)
    } catch (e: Exception) {
        println("hless: repo $url catalog failed: ${e.message}")
        return false
    }
    var allInstalled = true
    // The ones already there are not logged one by one: this may run every hour, and logPlugins lists them.
    for (plugin in choosePlugins(catalog, Config.plugins).filter { it.installationId == null }) {
        try {
            installWithConsent(client, url, plugin.internalName)
            println("hless: ${plugin.name} installed")
        } catch (e: EngineException) {
            allInstalled = false
            println("hless: ${plugin.name} failed: ${e.code} ${e.message}")
        } catch (e: Exception) {
            allInstalled = false
            println("hless: ${plugin.name} failed: ${e.message}")
        }
    }
    return allInstalled
}

/** The engine installs nothing from a repository before someone agreed to it once: configuring the repository was that. */
internal suspend fun installWithConsent(client: EngineClient, url: String, internalName: String) {
    try {
        client.install(url, internalName)
    } catch (e: EngineException) {
        if (e.code != "consent_required") throw e
        client.consent(url)
        client.install(url, internalName)
    }
}

/** `*` selects all entries; otherwise those with a listed `internalName`, ignoring case. */
fun choosePlugins(catalog: List<RepoPluginDto>, wanted: List<String>): List<RepoPluginDto> {
    if ("*" in wanted) return catalog
    return catalog.filter { plugin -> wanted.any { it.equals(plugin.internalName, ignoreCase = true) } }
}

private suspend fun logPlugins(client: EngineClient) {
    val plugins = try {
        client.plugins()
    } catch (e: Exception) {
        println("hless: could not list plugins: ${e.message}")
        return
    }
    println("hless: plugins")
    for (plugin in plugins) {
        println("  ${plugin.name}: state=${plugin.state}, providers=${plugin.providers.size}, lastError=${plugin.lastError}")
    }
}
