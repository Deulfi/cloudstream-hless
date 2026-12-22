package com.lagradost.hless

import com.lagradost.macos.CloudDirs
import java.io.File
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/** `HLESS_SANDBOX`: run the engine, and with it the extensions, in a bubblewrap child process. */
enum class SandboxMode {
    /** On for a shared server only: other people's settings are at stake there, which is worth the second JVM's ~150 MB. */
    AUTO,
    ON,
    OFF;

    companion object {
        fun parse(value: String): SandboxMode? = when (value.trim().lowercase()) {
            "auto" -> AUTO
            "on", "true", "1", "yes" -> ON
            "off", "false", "0", "no" -> OFF
            else -> null
        }
    }
}

/** What the sandbox's command line depends on: gathered by [EngineSandbox.find], fixed by hand in tests. */
data class SandboxHost(
    val bwrap: String,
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
    /** No new user namespaces inside: they are kernel attack surface the engine never needs. */
    val disableUserns: Boolean = true,
)

/** The engine cannot be sandboxed on this machine; the message says why. */
class SandboxUnavailable(reason: String) : Exception(reason)

/**
 * Runs the CloudStream engine as a child JVM inside bubblewrap (docs/linux-sandbox.md):
 * extension code then cannot read the addon's environment (its secrets), its
 * memory, `/data/hless` or anything else on the machine beyond the runtime, the
 * jar and the engine's own data. The addon talks to it over the same loopback
 * HTTP API as in-process.
 */
object EngineSandbox {
    const val MAIN_CLASS = "com.lagradost.hless.EngineMainKt"
    const val PUBLIC_EGRESS_PROPERTY = "hless.publicEgress"
    private const val ENGINE_HEAP_PROPERTY = "hless.engine.heapMb"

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

    /** JVM options the engine shares with the addon (it needs the module flags), by how they start ... */
    private val SHARED_OPTIONS = listOf("--add-modules=", "--enable-native-access=", "-Xss", "-XX:", "-D")

    /** ... except these, which [javaArgs] sets for the engine or which are the addon's alone. */
    private val OWN_OPTIONS = listOf(
        "-XX:ActiveProcessorCount", "-XX:ErrorFile",
        "-Dhless.", "-Dcs.cloudstream.home", "-Djava.io.tmpdir", "-Djava.awt.headless",
    )

    sealed class Choice {
        data class Sandbox(val host: SandboxHost) : Choice()
        data class InProcess(val warning: String?) : Choice()
        data class Refuse(val reason: String) : Choice()
    }

    /** Where the engine runs; [find] is asked only when a sandbox is wanted. */
    fun choose(mode: SandboxMode, shared: Boolean, find: () -> SandboxHost): Choice {
        if (mode == SandboxMode.OFF || mode == SandboxMode.AUTO && !shared) return Choice.InProcess(null)
        return try {
            Choice.Sandbox(find())
        } catch (e: SandboxUnavailable) {
            if (mode == SandboxMode.ON) Choice.Refuse("HLESS_SANDBOX=on, but the sandbox cannot start: ${e.message}")
            else Choice.InProcess(
                "extensions run inside the addon process (no sandbox): ${e.message}. " +
                    "They can read this server's settings and data. Install bubblewrap, or in Docker see " +
                    "docs/linux-sandbox.md; HLESS_SANDBOX=off silences this",
            )
        }
    }

    fun bwrapArgs(host: SandboxHost): List<String> = buildList {
        add(host.bwrap)
        addAll(listOf("--unshare-user", "--unshare-pid", "--unshare-ipc", "--unshare-uts", "--unshare-cgroup-try"))
        if (host.disableUserns) add("--disable-userns")
        // Its own session: no TIOCSTI keystrokes into a terminal hless was started from.
        add("--new-session")
        addAll(listOf("--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp"))
        addAll(listOf("--ro-bind", "/usr", "/usr"))
        for ((dir, target) in host.rootDirs) {
            addAll(if (target != null) listOf("--symlink", target, dir) else listOf("--ro-bind", dir, dir))
        }
        val readOnly = host.etcEntries + (listOf(host.javaHome) + host.classpath).filterNot { it.startsWith("/usr/") }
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
    fun environment(host: SandboxHost): Map<String, String> = mapOf(
        "HOME" to host.dataHome,
        "PATH" to "/usr/bin:/bin",
        "LANG" to host.lang,
        "TMPDIR" to "/tmp",
    )

    /** The options among the addon JVM's [arguments] that the engine's JVM should get too. */
    fun inheritedJvmOptions(arguments: List<String>): List<String> =
        arguments.filter { SHARED_OPTIONS.any(it::startsWith) && OWN_OPTIONS.none(it::startsWith) }

    /** Engine heap: the launcher's share for it (`-Dhless.engine.heapMb`), else as large as the addon's. */
    fun engineHeapMb(property: String?, addonMaxBytes: Long): Int =
        property?.toIntOrNull()?.takeIf { it >= 64 } ?: (addonMaxBytes / (1024 * 1024)).toInt().coerceAtLeast(160)

    /** The sandbox for this machine, proven by a trial run in it. */
    fun find(publicEgress: Boolean): SandboxHost {
        val host = detect(publicEgress)
        val failure = trial(host) ?: return host
        // bubblewrap before 0.8 does not know --disable-userns, and a container with a read-only
        // /proc/sys (Proxmox LXC) refuses it: the sandbox is worth having without it.
        if ("--disable-userns" !in failure && "max_user_namespaces" !in failure) throw SandboxUnavailable(failure)
        val without = host.copy(disableUserns = false)
        trial(without)?.let { throw SandboxUnavailable(it) }
        return without
    }

    private fun detect(publicEgress: Boolean): SandboxHost {
        if (!System.getProperty("os.name").startsWith("Linux")) throw SandboxUnavailable("not Linux")
        val bwrap = findBwrap() ?: throw SandboxUnavailable("bubblewrap (bwrap) is not installed")
        val javaHome = canonical(System.getProperty("java.home"))
        val dataHome = canonical(CloudDirs.home.path)
        return SandboxHost(
            bwrap = bwrap,
            javaBin = canonical("$javaHome/bin/java"),
            javaHome = javaHome,
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::canonical),
            dataHome = dataHome,
            addonData = File(dataHome, "hless").also { it.mkdirs() }.path,
            rootDirs = buildMap {
                for (dir in ROOT_DIRS) {
                    val path = Path.of(dir)
                    if (Files.isSymbolicLink(path)) put(dir, Files.readSymbolicLink(path).toString())
                    else if (Files.isDirectory(path)) put(dir, null)
                }
            },
            etcEntries = File("/etc").list().orEmpty()
                .filter { it in ETC_ALLOWED || it.startsWith("java") }
                .sorted().map { "/etc/$it" }
                // A dangling link (resolv.conf before the network is up) would fail the bind.
                .filter { File(it).exists() },
            jvmOptions = inheritedJvmOptions(ManagementFactory.getRuntimeMXBean().inputArguments),
            engineHeapMb = engineHeapMb(System.getProperty(ENGINE_HEAP_PROPERTY), Runtime.getRuntime().maxMemory()),
            processors = Runtime.getRuntime().availableProcessors(),
            publicEgress = publicEgress,
            lang = System.getenv("LANG").orEmpty().ifEmpty { "C.UTF-8" },
        )
    }

    /** Starts a JVM in exactly this sandbox and lets it print its version: null when that worked, else the reason. */
    private fun trial(host: SandboxHost): String? {
        val process = try {
            sandboxed(host, listOf(host.javaBin, "-version")).redirectErrorStream(true).start()
        } catch (e: IOException) {
            return e.message
        }
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return "timed out after 30 s"
        }
        if (process.exitValue() == 0) return null
        // Read only now: these are a few lines, far less than a pipe holds.
        val output = process.inputStream.bufferedReader().readLines()
        return output.lastOrNull { it.isNotBlank() }?.trim()?.take(200) ?: "exit status ${process.exitValue()}"
    }

    /**
     * Starts the engine. The token and the launch options go over its stdin
     * (never argv, which other users can read); stdin stays open, and the engine
     * exits when it closes, so it cannot outlive hless. Its output joins hless's.
     */
    fun start(host: SandboxHost, port: Int, token: String): Process {
        val process = sandboxed(host, javaArgs(host, port))
            .redirectOutput(ProcessBuilder.Redirect.INHERIT)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        process.outputStream.write("$token\n{}\n".toByteArray())
        process.outputStream.flush()
        return process
    }

    private fun sandboxed(host: SandboxHost, command: List<String>): ProcessBuilder {
        val builder = ProcessBuilder(bwrapArgs(host) + command)
        builder.environment().clear()
        builder.environment().putAll(environment(host))
        return builder
    }

    /**
     * hless without its engine is useless: when the child exits, so does hless,
     * and Docker or systemd restart both. On a normal shutdown the engine is
     * stopped by closing its stdin.
     */
    fun supervise(process: Process) {
        val stopping = AtomicBoolean(false)
        Runtime.getRuntime().addShutdownHook(Thread({
            stopping.set(true)
            runCatching { process.outputStream.close() }
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        }, "engine-stop"))
        process.onExit().thenAccept { exited ->
            if (!stopping.get()) {
                System.err.println("hless: engine exited with status ${exited.exitValue()}")
                exitProcess(1)
            }
        }
    }

    private fun canonical(path: String): String = File(path).canonicalPath

    private fun findBwrap(): String? =
        (System.getenv("PATH").orEmpty().split(File.pathSeparator) + listOf("/usr/bin", "/bin", "/usr/local/bin"))
            .map { File(it, "bwrap") }.firstOrNull { it.canExecute() }?.canonicalPath
}
