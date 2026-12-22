package com.lagradost.hless

import com.lagradost.macos.models.StreamLinkDto
import kotlinx.serialization.json.Json
import java.io.File
import java.lang.reflect.Proxy
import java.util.Base64
import kotlin.io.path.createTempDirectory

/** An engine that fails every call. A test's own client delegates to it and overrides what it needs. */
internal val unusedEngine = Proxy.newProxyInstance(
    EngineClient::class.java.classLoader, arrayOf(EngineClient::class.java),
) { _, method, _ -> error("not used: ${method.name}") } as EngineClient

internal object NoProbe : Prober {
    override suspend fun probe(link: StreamLinkDto): LinkFacts? = null
}

internal fun tempStore(clock: () -> Long = System::currentTimeMillis) =
    JsonFileStore(File(createTempDirectory("hless-test").toString(), "store.json"), clock)

/** The part of a person's link after `c~`, as the configuration page writes it. */
internal fun encodePrefs(prefs: Prefs): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(Json.encodeToString(prefs).toByteArray())
