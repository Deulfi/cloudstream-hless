package com.lagradost.hless

import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** `HLESS_SANDBOX`: run the engine, and with it the extensions, in a bubblewrap child process. */
enum class SandboxMode {
    AUTO, ON, OFF;

    companion object {
        fun parse(value: String?): SandboxMode? = when (value?.trim()?.lowercase()) {
            "auto" -> AUTO
            "on", "true", "1", "yes" -> ON
            "off", "false", "0", "no" -> OFF
            else -> null
        }
    }
}

/**
 * The facts the sandbox's command line depends on: gathered from the running
 * system by [EngineSandbox.detect], fixed by hand in tests.
 */
data class SandboxHost(
    val bwrap: String,
    /** `bwrap --version` as (major, minor), or null when unknown. */
    val bwrapVersion: Pair<Int, Int>?,
    val javaBin: String,
    val javaHome: String,
    val classpath: List<String>,
    /** The engine's data root (`cs.cloudstream.home`), read-write inside the sandbox. */
    val dataHome: String,
    /** The addon's own data under it, hidden from the engine. */
    val addonData: String,
    /** Top-level system directories: path → symlink target, or null for a real directory. Missing ones are left out. */
    val rootDirs: Map<String, String?>,
    /** Existing `/etc` entries the engine may read. */
    val etcEntries: List<String>,
    /** The addon JVM's own options worth repeating for the engine (module flags, GC, -D). */
    val jvmOptions: List<String>,
    val engineHeapMb: Int,
    val processors: Int,
    /** False when `HLESS_EXTENSIONS_LAN` lets extensions reach non-public addresses. */
    val publicEgress: Boolean,
    val lang: String,
    /**
     * `--disable-userns`: bubblewrap writes `/proc/sys/user/max_user_namespaces`
     * for it, which a container with a read-only `/proc/sys` (Proxmox LXC) refuses.
     */
    val disableUserns: Boolean = true,
)

/**
 * Runs the CloudStream engine as a child JVM inside bubblewrap (docs/linux-sandbox.md):
 * extension code then cannot read the addon's environment (its secrets), its
 * memory, `/data/hless` or anything else on the machine beyond the runtime, the
 * jar and the engine's own data. The engine itself is unchanged; the addon talks
 * to it over the same loopback HTTP API as in-process.
 */
object EngineSandbox {
    const val MAIN_CLASS = "com.lagradost.hless.EngineMainKt"

    /** Top-level directories that hold programs and libraries (merged-/usr systems have symlinks here). */
    private val ROOT_DIRS = listOf("/bin", "/sbin", "/lib", "/lib32", "/lib64", "/libx32")

    /**
     * What the engine may read in `/etc`: TLS roots, name resolution, time zone,
     * the user database (the JVM looks up its user name) and the JDK's own
     * configuration on Debian. Nothing else: `/etc` can hold this server's
     * secrets (the README's `/etc/hless.env`).
     */
    private val ETC_ALLOWED = listOf(
        "ssl", "ca-certificates", "pki", "crypto-policies",
        "resolv.conf", "hosts", "host.conf", "nsswitch.conf", "gai.conf",
        "localtime", "timezone", "passwd", "group",
        "ld.so.cache", "ld.so.conf", "ld.so.conf.d",
    )

    sealed class Choice {
        object Sandbox : Choice()
        data class InProcess(val warning: String?) : Choice()
        data class Refuse(val reason: String) : Choice()
    }

    /**
     * Whether to try the sandbox at all. `auto` sandboxes only a shared server
     * (`HLESS_SHARED`): there other people's settings are at stake, and the second
     * JVM's ~150 MB is worth it. A personal server sandboxes only with `on`.
     */
    fun wanted(mode: SandboxMode, shared: Boolean): Boolean =
        mode == SandboxMode.ON || (mode == SandboxMode.AUTO && shared)

    /** [failure]: why the sandbox cannot start here, or null when its trial run worked. */
    fun choose(mode: SandboxMode, shared: Boolean, failure: String?): Choice = when {
        !wanted(mode, shared) -> Choice.InProcess(null)
        failure == null -> Choice.Sandbox
        mode == SandboxMode.ON -> Choice.Refuse("HLESS_SANDBOX=on, but the sandbox cannot start: $failure")
        else -> Choice.InProcess(
            "extensions run inside the addon process (no sandbox): $failure. " +
                "They can read this server's settings and data. Install bubblewrap, or in Docker see " +
                "docs/linux-sandbox.md; HLESS_SANDBOX=off silences this",
        )
    }

    /** The whole command: bubblewrap, then the engine's JVM. */
    fun command(host: SandboxHost, port: Int): List<String> = bwrapArgs(host) + javaArgs(host, port)

    fun bwrapArgs(host: SandboxHost): List<String> = buildList {
        add(host.bwrap)
        addAll(listOf("--unshare-user", "--unshare-pid", "--unshare-ipc", "--unshare-uts", "--unshare-cgroup-try"))
        // No new user namespaces inside: they are kernel attack surface the engine never needs.
        val (major, minor) = host.bwrapVersion ?: (0 to 0)
        if (host.disableUserns && (major > 0 || minor >= 8)) {
            add("--disable-userns")
        }
        // Its own session: no TIOCSTI keystrokes into a terminal hless was started from.
        add("--new-session")
        addAll(listOf("--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp"))
        addAll(listOf("--ro-bind", "/usr", "/usr"))
        for ((dir, target) in host.rootDirs) {
            if (target != null) addAll(listOf("--symlink", target, dir)) else addAll(listOf("--ro-bind", dir, dir))
        }
        for (entry in host.etcEntries) addAll(listOf("--ro-bind", entry, entry))
        val readOnly = (listOf(host.javaHome) + host.classpath).distinct().filterNot { underUsr(it) }
        for (path in readOnly) addAll(listOf("--ro-bind", path, path))
        addAll(listOf("--bind", host.dataHome, host.dataHome))
        // Mounted after the data root, so it covers the addon's folder inside it.
        addAll(listOf("--tmpfs", host.addonData))
        addAll(listOf("--chdir", host.dataHome))
        add("--")
    }

    fun javaArgs(host: SandboxHost, port: Int): List<String> = buildList {
        add(host.javaBin)
        addAll(host.jvmOptions)
        add("-Xms16m")
        add("-Xmx${host.engineHeapMb}m")
        // Its own cgroup view may hide the container's CPU limit.
        add("-XX:ActiveProcessorCount=${host.processors}")
        add("-Djava.io.tmpdir=/tmp")
        add("-Djava.awt.headless=true")
        add("-Dcs.cloudstream.home=${host.dataHome}")
        add("-D$PUBLIC_EGRESS_PROPERTY=${host.publicEgress}")
        add("-cp")
        add(host.classpath.joinToString(File.pathSeparator))
        add(MAIN_CLASS)
        add(port.toString())
    }

    /** The engine's complete environment: none of the addon's (`HLESS_*` secrets included). */
    fun environment(host: SandboxHost): Map<String, String> = linkedMapOf(
        "HOME" to host.dataHome,
        "PATH" to "/usr/bin:/bin",
        "LANG" to host.lang,
        "TMPDIR" to "/tmp",
    )

    /**
     * The addon JVM's options the engine should share: module flags (the engine
     * needs `jdk.incubator.foreign`), `-XX:` tuning and `-D` properties. Not the
     * heap or processor count (set per engine), not debugger agents, not hless's
     * own properties, the data root or the temp directory (set by [javaArgs]).
     */
    fun inheritedJvmOptions(arguments: List<String>): List<String> {
        val result = mutableListOf<String>()
        var index = 0
        while (index < arguments.size) {
            val argument = arguments[index]
            val withValue = argument == "--add-modules" || argument == "--enable-native-access"
            when {
                withValue -> { result += argument; arguments.getOrNull(index + 1)?.let { result += it }; index++ }
                argument.startsWith("--add-modules=") || argument.startsWith("--enable-native-access=") -> result += argument
                argument.startsWith("-XX:ActiveProcessorCount") || argument.startsWith("-XX:ErrorFile") -> {}
                argument.startsWith("-XX:") || argument.startsWith("-Xss") -> result += argument
                argument.startsWith("-D") -> {
                    val name = argument.removePrefix("-D").substringBefore('=')
                    if (!name.startsWith("hless.") && name !in OWN_PROPERTIES) result += argument
                }
            }
            index++
        }
        return result
    }

    /** `bubblewrap 0.9.0` → (0, 9). */
    fun parseVersion(output: String): Pair<Int, Int>? =
        Regex("""(\d+)\.(\d+)""").find(output)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

    /** Engine heap: the launcher's share for it (`-Dhless.engine.heapMb`), else as large as the addon's. */
    fun engineHeapMb(property: String?, addonMaxBytes: Long): Int =
        property?.toIntOrNull()?.takeIf { it >= 64 } ?: (addonMaxBytes / (1024 * 1024)).toInt().coerceAtLeast(160)

    /** Looks at this machine; null with the reason when bubblewrap cannot be used at all. */
    fun detect(publicEgress: Boolean): Pair<SandboxHost?, String?> {
        if (!System.getProperty("os.name").orEmpty().startsWith("Linux")) return null to "not Linux"
        val bwrap = findBwrap() ?: return null to "bubblewrap (bwrap) is not installed"
        val version = runCatching { run(listOf(bwrap, "--version"), emptyMap(), 5).second }.getOrNull()?.let(::parseVersion)
        val javaHome = canonical(System.getProperty("java.home"))
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator).filter { it.isNotBlank() }.map(::canonical)
        val dataHome = canonical(com.lagradost.macos.CloudDirs.home.path)
        val addonData = File(dataHome, "hless").also { it.mkdirs() }.path
        val rootDirs = linkedMapOf<String, String?>()
        for (dir in ROOT_DIRS) {
            val path = Path.of(dir)
            when {
                Files.isSymbolicLink(path) -> rootDirs[dir] = Files.readSymbolicLink(path).toString()
                Files.isDirectory(path) -> rootDirs[dir] = null
            }
        }
        val etc = File("/etc").list().orEmpty()
            .filter { it in ETC_ALLOWED || it.startsWith("java") }
            .sorted().map { "/etc/$it" }
            // A dangling link (resolv.conf before the network is up) would fail the bind.
            .filter { File(it).exists() }
        val host = SandboxHost(
            bwrap = bwrap,
            bwrapVersion = version,
            javaBin = canonical(File(javaHome, "bin/java").path),
            javaHome = javaHome,
            classpath = classpath,
            dataHome = dataHome,
            addonData = addonData,
            rootDirs = rootDirs,
            etcEntries = etc,
            jvmOptions = inheritedJvmOptions(ManagementFactory.getRuntimeMXBean().inputArguments),
            engineHeapMb = engineHeapMb(System.getProperty(ENGINE_HEAP_PROPERTY), Runtime.getRuntime().maxMemory()),
            processors = Runtime.getRuntime().availableProcessors(),
            publicEgress = publicEgress,
            lang = System.getenv("LANG")?.takeIf { SAFE_LANG.matches(it) } ?: "C.UTF-8",
        )
        return host to null
    }

    /**
     * Starts a JVM in exactly the sandbox the engine will get and lets it print
     * its version: null when that worked, else the reason (bubblewrap's message).
     */
    /**
     * [trial], and when only `--disable-userns` is refused (a read-only
     * `/proc/sys`), the sandbox without it: the host to use and the failure, if any.
     */
    fun settle(host: SandboxHost): Pair<SandboxHost, String?> {
        val failure = trial(host) ?: return host to null
        if (!host.disableUserns || !failure.contains("max_user_namespaces")) return host to failure
        val without = host.copy(disableUserns = false)
        return without to trial(without)
    }

    fun trial(host: SandboxHost): String? {
        val command = bwrapArgs(host) + listOf(host.javaBin, "-Xshare:auto", "-version")
        val (status, output) = runCatching { run(command, environment(host), 30) }
            .getOrElse { return "${it.javaClass.simpleName}: ${it.message}" }
        if (status == 0) return null
        val line = output.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() } ?: "exit status $status"
        return line.take(200)
    }

    /**
     * Starts the engine. The token and the launch options go over its stdin
     * (never argv, which other users can read); stdin stays open, and the engine
     * exits when it closes, so it cannot outlive hless. Its output joins hless's.
     */
    fun start(host: SandboxHost, port: Int, token: String): Process {
        val builder = ProcessBuilder(command(host, port))
            .redirectOutput(ProcessBuilder.Redirect.INHERIT)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
        builder.environment().clear()
        builder.environment().putAll(environment(host))
        val process = builder.start()
        process.outputStream.write("$token\n{}\n".toByteArray())
        process.outputStream.flush()
        return process
    }

    /**
     * hless without its engine is useless: when the child exits, so does hless,
     * and Docker or systemd restart both. On a normal shutdown the engine is
     * stopped by closing its stdin.
     */
    fun supervise(process: Process) {
        val stopping = java.util.concurrent.atomic.AtomicBoolean(false)
        Runtime.getRuntime().addShutdownHook(Thread({
            stopping.set(true)
            runCatching { process.outputStream.close() }
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        }, "engine-stop"))
        process.onExit().thenAccept { exited ->
            if (!stopping.get()) {
                System.err.println("hless: engine exited with status ${exited.exitValue()}")
                kotlin.system.exitProcess(1)
            }
        }
    }

    const val PUBLIC_EGRESS_PROPERTY = "hless.publicEgress"
    const val ENGINE_HEAP_PROPERTY = "hless.engine.heapMb"
    private val OWN_PROPERTIES = setOf("cs.cloudstream.home", "java.io.tmpdir", "java.awt.headless")
    private val SAFE_LANG = Regex("^[A-Za-z]{1,3}(_[A-Za-z]{2})?(\\.[A-Za-z0-9-]+)?$")

    private fun underUsr(path: String) = path == "/usr" || path.startsWith("/usr/")

    private fun canonical(path: String): String = runCatching { File(path).canonicalPath }.getOrDefault(path)

    private fun findBwrap(): String? {
        val dirs = System.getenv("PATH").orEmpty().split(File.pathSeparator) + listOf("/usr/bin", "/bin", "/usr/local/bin")
        return dirs.filter { it.isNotBlank() }.map { File(it, "bwrap") }.firstOrNull { it.canExecute() }?.let { canonical(it.path) }
    }

    /** Runs [command] to completion: (exit status, combined output). */
    private fun run(command: List<String>, environment: Map<String, String>, timeoutSeconds: Long): Pair<Int, String> {
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        builder.environment().clear()
        builder.environment().putAll(environment)
        val process = builder.start()
        process.outputStream.close()
        val output = StringBuilder()
        val reader = Thread { runCatching { output.append(process.inputStream.bufferedReader().readText()) } }.apply { start() }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1_000)
            return -1 to "timed out after $timeoutSeconds s"
        }
        reader.join(1_000)
        return process.exitValue() to output.toString()
    }
}
