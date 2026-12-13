package com.lagradost.hless

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.security.SecureRandom

fun main() {
    System.setProperty("java.awt.headless", "true")
    for (warning in Config.warnings()) println("hless: WARNING: $warning")
    val token = ByteArray(32)
        .also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    startEngine(token)
    IdleMemory.start()

    val client = OkHttpEngineClient("http://127.0.0.1:${Config.enginePort}", token)
    val titles = TitleSource()
    Runtime.getRuntime().addShutdownHook(Thread({ HlessStores.shutdown() }, "hless-shutdown"))

    try {
        runBlocking { client.awaitReady(timeoutMs = 120_000) }
    } catch (e: Exception) {
        System.err.println("hless: engine not ready: ${e.message}")
        kotlin.system.exitProcess(1)
    }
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
    startAddonServer(StreamServiceImpl(client, titles, providers = providers), client, providers)
}

/**
 * In a bubblewrap child process when [Config.sandbox] allows and the machine
 * can (docs/linux-sandbox.md), else in this process as before.
 */
private fun startEngine(token: String) {
    val (detected, unavailable) = if (!EngineSandbox.wanted(Config.sandbox, Config.shared)) null to null
    else EngineSandbox.detect(publicEgress = !Config.extensionsLan)
    val (host, failure) = if (unavailable != null || detected == null) detected to unavailable
    else EngineSandbox.settle(detected)
    when (val choice = EngineSandbox.choose(Config.sandbox, Config.shared, failure)) {
        is EngineSandbox.Choice.Refuse -> {
            System.err.println("hless: ${choice.reason}")
            kotlin.system.exitProcess(1)
        }
        EngineSandbox.Choice.Sandbox -> {
            val sandbox = host!!
            EngineSandbox.supervise(EngineSandbox.start(sandbox, Config.enginePort, token))
            val nested = if (sandbox.disableUserns) "" else ", nested user namespaces allowed: /proc/sys is read-only here"
            println("hless: engine sandboxed (bwrap, ${sandbox.engineHeapMb} MB heap$nested)")
        }
        is EngineSandbox.Choice.InProcess -> {
            choice.warning?.let { println("hless: WARNING: $it") }
            // Extensions run in this process, without a sandbox or the worker egress proxy: keep their
            // traffic (and that of the pages they follow) off loopback and the LAN unless told otherwise.
            com.lagradost.macos.network.PublicEgress.configure(allowLan = Config.extensionsLan)
            com.lagradost.macos.SolveBridge.solverAgent = null
            // The engine is started in-process with its own bearer token, handed over
            // via argv (SEC-02 warns but accepts; stdin is for external supervisors).
            Thread({
                com.lagradost.macos.main(arrayOf(Config.enginePort.toString(), token))
            }, "engine").apply { isDaemon = true }.start()
        }
    }
}
