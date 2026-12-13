package com.lagradost.hless

/**
 * The engine's entry point inside the sandbox ([EngineSandbox]): the unchanged
 * CloudStream engine with hless's egress rule. Arguments: `<port>`; the token
 * and the launch options arrive on stdin, and the engine exits when stdin closes.
 */
fun main(args: Array<String>) {
    System.setProperty("java.awt.headless", "true")
    com.lagradost.macos.network.PublicEgress.configure(
        allowLan = System.getProperty(EngineSandbox.PUBLIC_EGRESS_PROPERTY) == "false",
    )
    com.lagradost.macos.SolveBridge.solverAgent = null
    IdleMemory.start()
    com.lagradost.macos.main(args)
}
