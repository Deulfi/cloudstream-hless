package com.lagradost.hless

import com.lagradost.macos.SolveBridge
import com.lagradost.macos.network.PublicEgress
import com.lagradost.macos.main as engineMain

/**
 * The engine's entry point inside the sandbox ([EngineSandbox]). Arguments: `<port>`; the token and
 * the launch options arrive on stdin, and the engine exits when stdin closes.
 */
fun main(args: Array<String>) {
    IdleMemory.start()
    runEngine(args, allowLan = System.getProperty(EngineSandbox.PUBLIC_EGRESS_PROPERTY) == "false")
}

/** Runs the CloudStream engine with hless's rules; never returns. */
internal fun runEngine(args: Array<String>, allowLan: Boolean) {
    // Extensions run without the engine's worker processes here, so nothing else keeps their
    // traffic (and that of the pages they follow) off loopback and the LAN.
    PublicEgress.configure(allowLan)
    SolveBridge.solverAgent = null
    engineMain(args)
}
