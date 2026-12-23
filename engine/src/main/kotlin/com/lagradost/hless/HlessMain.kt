package com.lagradost.hless

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import kotlin.concurrent.thread
import kotlin.system.exitProcess

private const val ENGINE_START_S = 120L

fun main() {
    System.setProperty("java.awt.headless", "true")
    for (warning in Config.warnings()) println("hless: WARNING: $warning")
    val token = ByteArray(32)
        .also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    dropOldTranslations()
    startEngine(token)
    IdleMemory.start()
    Runtime.getRuntime().addShutdownHook(Thread({ HlessStores.flush() }, "hless-shutdown"))

    val client = OkHttpEngineClient("http://127.0.0.1:${Config.enginePort}", token)
    runBlocking {
        withTimeoutOrNull(ENGINE_START_S * 1_000) { while (!client.isReady()) delay(500) }
    } ?: fail("engine not ready after $ENGINE_START_S s")
    println("hless: engine ready on 127.0.0.1:${Config.enginePort}")

    // Background work lives in its own scope: the addon server below blocks this thread,
    // and a coroutine started in runBlocking could never run again once it does.
    val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    Config.solverUrl?.let { url ->
        println("hless: solver loop started ($url)")
        SolverLoop(client, url).start(background)
    }
    // The server answers at once, also on a first start that still has extensions to
    // install; those providers simply appear when they are ready.
    background.launch { bootstrap(client) }
    val providers = ProviderCache(client)
    startAddonServer(StreamServiceImpl(client, providers = providers), client, providers)
}

/** In a bubblewrap child process (docs/linux-sandbox.md) when [Config.sandbox] asks for one, else in this process. */
private fun startEngine(token: String) {
    val choice = EngineSandbox.choose(Config.sandbox, Config.shared) {
        EngineSandbox.find(publicEgress = !Config.extensionsLan)
    }
    when (choice) {
        is EngineSandbox.Choice.Refuse -> fail(choice.reason)
        is EngineSandbox.Choice.Sandbox -> {
            EngineSandbox.supervise(EngineSandbox.start(choice.host, Config.enginePort, token))
            val nested = if (choice.host.disableUserns) "" else ", nested user namespaces allowed"
            println("hless: engine sandboxed (bwrap, ${choice.host.engineHeapMb} MB heap$nested)")
        }
        is EngineSandbox.Choice.InProcess -> {
            choice.warning?.let { println("hless: WARNING: $it") }
            // The engine warns about a token in its arguments; these are on no command line.
            thread(name = "engine", isDaemon = true) {
                runEngine(arrayOf(Config.enginePort.toString(), token), allowLan = Config.extensionsLan)
            }
        }
    }
}

private fun fail(reason: String): Nothing {
    System.err.println("hless: $reason")
    exitProcess(1)
}
