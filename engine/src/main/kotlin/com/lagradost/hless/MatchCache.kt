package com.lagradost.hless

import com.lagradost.macos.CloudDirs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * A small key-value store in one JSON file: `{key: {"at": <epochMs>, "value": …}}`.
 * It is kept in memory; the file is replaced as a whole, at most once every 30 s and on
 * [flush], by a thread of its own, so a request never waits for the disk.
 */
class JsonFileStore(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
    /** How long entries whose value is null ("not there") are kept; the others stay for 31 days. */
    private val nullMaxAgeMs: Long = MAX_AGE_MS,
) {
    private val data = ConcurrentHashMap<String, JsonObject>()
    private val lastSaveAt = AtomicLong()

    init {
        val stored = runCatching { Json.parseToJsonElement(file.readText()) as JsonObject }.getOrNull()
        stored?.forEach { (key, entry) -> if (entry is JsonObject) data[key] = entry }
        dropOld()
    }

    private fun ageOf(entry: JsonObject): Long = clock() - (entry.text("at")?.toLongOrNull() ?: 0)

    private fun dropOld() {
        data.values.removeIf { ageOf(it) > if (it["value"] == JsonNull) nullMaxAgeMs else MAX_AGE_MS }
    }

    /** The value of [key], unless it was stored [maxAgeMs] ago or earlier. */
    fun get(key: String, maxAgeMs: Long = Long.MAX_VALUE): JsonElement? =
        data[key]?.takeIf { ageOf(it) < maxAgeMs }?.get("value")

    /** The keys that start with [prefix]. */
    fun keys(prefix: String): List<String> = data.keys.filter { it.startsWith(prefix) }

    fun put(key: String, value: JsonElement) {
        data[key] = buildJsonObject {
            put("at", clock())
            put("value", value)
        }
        saveIfDue()
    }

    fun remove(key: String) {
        if (data.remove(key) != null) saveIfDue()
    }

    private fun saveIfDue() {
        val now = clock()
        val last = lastSaveAt.get()
        if (now - last >= SAVE_EVERY_MS && lastSaveAt.compareAndSet(last, now)) saver.execute { save() }
    }

    /** Writes the file now and waits for it. */
    fun flush() {
        saver.submit { save() }.get()
    }

    private fun save() {
        try {
            dropOld()
            file.parentFile.mkdirs()
            val temp = File("${file.path}.tmp")
            temp.writeText(Json.encodeToString(JsonObject(data)))
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            println("hless: could not save ${file.name}: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        val MAX_AGE_MS = TimeUnit.DAYS.toMillis(31)
        const val SAVE_EVERY_MS = 30_000L

        /** One thread for all stores, so no file is ever written twice at the same time. */
        val saver = Executors.newSingleThreadExecutor { task -> Thread(task, "hless-store-save").apply { isDaemon = true } }
    }
}

/** The value of [key] as a [T]; null when there is none, it is too old or it is something else. */
internal inline fun <reified T> JsonFileStore.read(key: String, maxAgeMs: Long = Long.MAX_VALUE): T? =
    get(key, maxAgeMs)?.let { value -> runCatching { Json.decodeFromJsonElement<T>(value) }.getOrNull() }

internal inline fun <reified T> JsonFileStore.write(key: String, value: T) = put(key, Json.encodeToJsonElement(value))

/**
 * The address of a title's page at a provider, or that the provider does not have it.
 * The resolver picks the [title] keys: a whole title, one season or one episode.
 */
class MatchCache(private val store: JsonFileStore) {
    sealed interface Entry {
        data class Hit(val url: String) : Entry
        data object Miss : Entry
        data object Absent : Entry
    }

    fun lookup(title: String, providerId: String, missTtlMs: Long = MISS_TTL_MS): Entry {
        val key = key(title, providerId)
        return when (val url = store.get(key, HIT_TTL_MS)) {
            null -> Entry.Absent
            JsonNull -> if (store.get(key, missTtlMs) == null) Entry.Absent else Entry.Miss
            else -> Entry.Hit(url.jsonPrimitive.content)
        }
    }

    fun store(title: String, providerId: String, url: String?) = store.put(key(title, providerId), JsonPrimitive(url))

    fun forget(title: String, providerId: String) = store.remove(key(title, providerId))

    private fun key(title: String, providerId: String) = "$title|$providerId"

    companion object {
        private val HIT_TTL_MS = TimeUnit.DAYS.toMillis(30)
        private val MISS_TTL_MS = TimeUnit.MINUTES.toMillis(10)
        /** For "this site does not have the series at all". */
        val SERIES_MISS_TTL_MS = TimeUnit.HOURS.toMillis(3)
    }
}

/** The process-wide stores, in the engine's data directory. */
object HlessStores {
    private val dataDir = File(CloudDirs.home, "hless")

    val matchStore = JsonFileStore(File(dataDir, "matches.json"), nullMaxAgeMs = MatchCache.SERIES_MISS_TTL_MS)
    val titleStore = JsonFileStore(File(dataDir, "titles.json"))
    val kitsuStore = JsonFileStore(File(dataDir, "kitsu.json"))
    val statsStore = JsonFileStore(File(dataDir, "stats.json"))

    fun flush() = listOf(matchStore, titleStore, kitsuStore, statsStore).forEach { it.flush() }
}
