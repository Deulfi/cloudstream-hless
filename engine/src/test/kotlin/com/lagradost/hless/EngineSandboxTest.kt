package com.lagradost.hless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngineSandboxTest {

    private val host = SandboxHost(
        bwrap = "/usr/bin/bwrap",
        bwrapVersion = 0 to 9,
        javaBin = "/opt/java/openjdk/bin/java",
        javaHome = "/opt/java/openjdk",
        classpath = listOf("/app/daemon.jar"),
        dataHome = "/data",
        addonData = "/data/hless",
        rootDirs = linkedMapOf("/bin" to "usr/bin", "/lib" to "usr/lib", "/lib64" to "usr/lib64"),
        etcEntries = listOf("/etc/hosts", "/etc/passwd", "/etc/resolv.conf", "/etc/ssl"),
        jvmOptions = listOf("--add-modules=jdk.incubator.foreign", "-XX:+UseSerialGC"),
        engineHeapMb = 320,
        processors = 2,
        publicEgress = true,
        lang = "C.UTF-8",
    )

    /** The bwrap options as (option, operands) groups, for order-sensitive checks. */
    private fun mounts(args: List<String>): List<List<String>> {
        val arity = mapOf("--ro-bind" to 2, "--bind" to 2, "--symlink" to 2, "--tmpfs" to 1, "--proc" to 1, "--dev" to 1, "--chdir" to 1)
        val groups = mutableListOf<List<String>>()
        var index = 1
        while (index < args.size && args[index] != "--") {
            val n = arity[args[index]] ?: 0
            groups += args.subList(index, index + 1 + n)
            index += 1 + n
        }
        return groups
    }

    @Test
    fun `the engine gets new namespaces, its own proc and tmp, and no new user namespaces`() {
        val args = EngineSandbox.bwrapArgs(host)
        assertEquals("/usr/bin/bwrap", args.first())
        assertEquals("--", args.last())
        for (flag in listOf("--unshare-user", "--unshare-pid", "--unshare-ipc", "--unshare-uts", "--new-session", "--disable-userns")) {
            assertTrue(flag in args, flag)
        }
        // The network stays shared (PublicEgress still applies); never all namespaces at once.
        assertFalse("--unshare-net" in args)
        assertFalse("--unshare-all" in args)
        val groups = mounts(args)
        assertTrue(listOf("--proc", "/proc") in groups)
        assertTrue(listOf("--tmpfs", "/tmp") in groups)
        assertTrue(listOf("--dev", "/dev") in groups)
    }

    @Test
    fun `an old bubblewrap does without --disable-userns`() {
        assertFalse("--disable-userns" in EngineSandbox.bwrapArgs(host.copy(bwrapVersion = 0 to 6)))
        assertFalse("--disable-userns" in EngineSandbox.bwrapArgs(host.copy(bwrapVersion = null)))
        assertTrue("--disable-userns" in EngineSandbox.bwrapArgs(host.copy(bwrapVersion = 1 to 0)))
        // A read-only /proc/sys (Proxmox LXC) refuses it: the sandbox goes on without it.
        assertFalse("--disable-userns" in EngineSandbox.bwrapArgs(host.copy(bwrapVersion = 1 to 0, disableUserns = false)))
    }

    @Test
    fun `system, runtime and jar are read-only, only the data root is writable, and the addon's data is hidden`() {
        val groups = mounts(EngineSandbox.bwrapArgs(host))
        assertTrue(listOf("--ro-bind", "/usr", "/usr") in groups)
        assertTrue(listOf("--symlink", "usr/lib", "/lib") in groups)
        assertTrue(listOf("--ro-bind", "/opt/java/openjdk", "/opt/java/openjdk") in groups)
        assertTrue(listOf("--ro-bind", "/app/daemon.jar", "/app/daemon.jar") in groups)
        assertTrue(listOf("--ro-bind", "/etc/ssl", "/etc/ssl") in groups)
        assertEquals(listOf(listOf("--bind", "/data", "/data")), groups.filter { it.first() == "--bind" })
        val data = groups.indexOf(listOf("--bind", "/data", "/data"))
        val mask = groups.indexOf(listOf("--tmpfs", "/data/hless"))
        assertTrue(mask > data, "the mask must be mounted over the data root, not under it")
        // Never the whole of /etc or /: they hold this server's secrets.
        assertFalse(groups.any { it.size == 3 && (it[1] == "/etc" || it[1] == "/") })
    }

    @Test
    fun `a runtime under usr is not bound twice and a real lib directory is bound as it is`() {
        val debian = host.copy(
            javaHome = "/usr/lib/jvm/java-17-openjdk-amd64",
            javaBin = "/usr/lib/jvm/java-17-openjdk-amd64/bin/java",
            rootDirs = linkedMapOf("/lib" to null),
        )
        val groups = mounts(EngineSandbox.bwrapArgs(debian))
        assertFalse(groups.any { it.getOrNull(1) == "/usr/lib/jvm/java-17-openjdk-amd64" })
        assertTrue(listOf("--ro-bind", "/lib", "/lib") in groups)
    }

    @Test
    fun `the engine JVM runs EngineMain on the port with its own heap and the egress rule`() {
        val args = EngineSandbox.javaArgs(host, 17171)
        assertEquals("/opt/java/openjdk/bin/java", args.first())
        assertEquals(listOf(EngineSandbox.MAIN_CLASS, "17171"), args.takeLast(2))
        assertTrue("--add-modules=jdk.incubator.foreign" in args)
        assertTrue("-Xmx320m" in args)
        assertTrue("-XX:ActiveProcessorCount=2" in args)
        assertTrue("-Dcs.cloudstream.home=/data" in args)
        assertTrue("-Dhless.publicEgress=true" in args)
        assertTrue("-Dhless.publicEgress=false" in EngineSandbox.javaArgs(host.copy(publicEgress = false), 17171))
        assertEquals("/app/daemon.jar", args[args.indexOf("-cp") + 1])
        // No token on the command line: it goes over stdin.
        assertEquals(1, args.count { it == "17171" })
    }

    @Test
    fun `the engine's environment is built from scratch`() {
        val env = EngineSandbox.environment(host)
        assertEquals(setOf("HOME", "PATH", "LANG", "TMPDIR"), env.keys)
        assertTrue(env.keys.none { it.startsWith("HLESS_") })
        assertEquals("/data", env["HOME"])
    }

    @Test
    fun `the addon's JVM options pass on without heap, agents or hless's own properties`() {
        val parent = listOf(
            "--add-modules=jdk.incubator.foreign", "--enable-native-access=ALL-UNNAMED",
            "-XX:TieredStopAtLevel=1", "-Xms16m", "-Xmx512m", "-XX:+UseSerialGC",
            "-XX:ActiveProcessorCount=4", "-Dsun.net.inetaddr.ttl=600", "-Djava.awt.headless=true",
            "-Dcs.cloudstream.home=/data", "-Dhless.engine.heapMb=320", "-agentlib:jdwp=transport=dt_socket",
            "-javaagent:/x.jar", "--add-modules", "jdk.net",
        )
        assertEquals(
            listOf(
                "--add-modules=jdk.incubator.foreign", "--enable-native-access=ALL-UNNAMED",
                "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Dsun.net.inetaddr.ttl=600",
                "--add-modules", "jdk.net",
            ),
            EngineSandbox.inheritedJvmOptions(parent),
        )
    }

    @Test
    fun `auto on a shared server falls back with a warning, on refuses, off stays quiet`() {
        assertEquals(EngineSandbox.Choice.Sandbox, EngineSandbox.choose(SandboxMode.AUTO, true, null))
        assertEquals(EngineSandbox.Choice.Sandbox, EngineSandbox.choose(SandboxMode.ON, false, null))
        val fallback = assertIs<EngineSandbox.Choice.InProcess>(EngineSandbox.choose(SandboxMode.AUTO, true, "bwrap: No permissions"))
        assertTrue(fallback.warning!!.contains("bwrap: No permissions"))
        assertTrue(fallback.warning!!.contains("HLESS_SANDBOX=off"))
        val refused = assertIs<EngineSandbox.Choice.Refuse>(EngineSandbox.choose(SandboxMode.ON, false, "not Linux"))
        assertTrue(refused.reason.contains("not Linux"))
        assertEquals(EngineSandbox.Choice.InProcess(null), EngineSandbox.choose(SandboxMode.OFF, true, "anything"))
    }

    @Test
    fun `auto on a personal server runs in-process without a warning or a trial`() {
        assertFalse(EngineSandbox.wanted(SandboxMode.AUTO, shared = false))
        assertTrue(EngineSandbox.wanted(SandboxMode.AUTO, shared = true))
        assertTrue(EngineSandbox.wanted(SandboxMode.ON, shared = false))
        assertFalse(EngineSandbox.wanted(SandboxMode.OFF, shared = true))
        assertEquals(EngineSandbox.Choice.InProcess(null), EngineSandbox.choose(SandboxMode.AUTO, false, null))
    }

    @Test
    fun `settings, versions and heap parse`() {
        assertEquals(SandboxMode.ON, SandboxMode.parse(" True "))
        assertEquals(SandboxMode.OFF, SandboxMode.parse("no"))
        assertEquals(SandboxMode.AUTO, SandboxMode.parse("AUTO"))
        assertNull(SandboxMode.parse("maybe"))
        assertEquals(0 to 9, EngineSandbox.parseVersion("bubblewrap 0.9.0\n"))
        assertNull(EngineSandbox.parseVersion("bwrap: unknown option"))
        assertEquals(300, EngineSandbox.engineHeapMb("300", 1L shl 30))
        assertEquals(1024, EngineSandbox.engineHeapMb(null, 1L shl 30))
        assertEquals(1024, EngineSandbox.engineHeapMb("junk", 1L shl 30))
        assertEquals(160, EngineSandbox.engineHeapMb(null, 64L shl 20))
    }
}
