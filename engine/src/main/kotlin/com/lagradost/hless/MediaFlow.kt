package com.lagradost.hless

import com.lagradost.macos.models.StreamLinkDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The MediaFlow proxy: turns engine links into MediaFlow URLs, and wakes the server's one, which may sleep when unused. */
object MediaFlow {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()
    @Volatile private var lastWakeOkAt = 0L
    private val wakeRunning = AtomicBoolean(false)

    /** True when both the URL and the password are configured. */
    fun configured(): Boolean = Config.mediaflowUrl != null && Config.mediaflowPassword != null

    /** The MediaFlow proxy URL for one engine link. */
    fun wrap(base: String, password: String, link: StreamLinkDto): String {
        val path = when (link.type) {
            "M3U8" -> "/proxy/hls/manifest.m3u8"
            "DASH" -> "/proxy/mpd/manifest.m3u8"
            else -> "/proxy/stream"
        }
        val builder = (base + path).toHttpUrl().newBuilder()
            .addQueryParameter("d", link.url)
            .addQueryParameter("api_password", password)
        for ((name, value) in link.headers) {
            builder.addQueryParameter("h_" + name.lowercase(), value)
        }
        if (link.type == "DASH" && link.drm != null) {
            link.drm.kid?.let { builder.addQueryParameter("key_id", it) }
            builder.addQueryParameter("key", link.drm.key)
        }
        return builder.build().toString()
    }

    /** The configured wrapper for one link, or null when MediaFlow is not configured. */
    fun wrap(link: StreamLinkDto): String? {
        val base = Config.mediaflowUrl ?: return null
        val password = Config.mediaflowPassword ?: return null
        return wrap(base, password, link)
    }

    /**
     * Asks the server's MediaFlow for `/health` until it answers 200, at most 30 times. Skipped
     * when there is none, when it answered less than 60 s ago, or while another wake is running.
     */
    fun wake(scope: CoroutineScope) {
        if (!configured() || System.currentTimeMillis() - lastWakeOkAt < 60_000) return
        if (!wakeRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                val health = Request.Builder().url("${Config.mediaflowUrl}/health").build()
                repeat(30) {
                    if (runCatching { client.newCall(health).await { it.code == 200 } }.getOrDefault(false)) {
                        lastWakeOkAt = System.currentTimeMillis()
                        return@launch
                    }
                    delay(1_000)
                }
            } finally {
                wakeRunning.set(false)
            }
        }
    }
}
