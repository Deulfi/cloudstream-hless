# Sandboxing extensions on Linux

**Status:** Phase 1 (design) and a first implementation (`HLESS_SANDBOX`, 0.4.0).
**Problem:** On Linux, hless runs the CloudStream engine, and with it every
installed extension, inside the addon's own JVM. Extension code is third-party
and auto-updated. Today it can read everything the addon holds: `HLESS_SECRET`,
the MediaFlow password and the TMDB key (process environment and memory), the
engine token, `/data` (including `/data/hless/id.key`, the key that signs `hless:`
ids) and every file the `hless` user can read on the host.

0.3.5 limited the damage (public-only egress via `PublicEgress`, a non-root
user, `HLESS_EXTENSION_UPDATES=false`, systemd hardening), but none of it is a
boundary: `PublicEgress` is an OkHttp interceptor that extension code can
bypass with a plain `Socket`, and the non-root user is the same user that owns
the secrets.

## Summary

- **Recommendation:** run the engine (unchanged, extensions in-process as
  today) as a **child JVM inside bubblewrap**, the Linux version of ADR-0015's
  "confine the whole engine". The addon keeps the secrets and talks to the
  engine over the loopback HTTP API it already uses. The child gets an empty
  environment, its own user/PID/IPC/UTS namespaces, a read-only view of the
  runtime, read-write access only to the engine's data with `/data/hless`
  hidden, and its own `/proc` and `/tmp`.
- **Setting:** `HLESS_SANDBOX=auto|on|off`, default `auto`: on a shared server
  (`HLESS_SHARED`) sandboxed when `bwrap` works, otherwise today's in-process
  mode plus a startup warning; a personal server runs in-process (0.4.2). `on`
  always sandboxes and refuses to start without it.
- **Cost:** one extra JVM (about 60–100 MB resident), about 1 s more at startup,
  **no added latency** on search or links calls (they are loopback HTTP today
  too), about 320 lines of hless-side Kotlin, **no edits to the engine code**
  (`com.lagradost.macos`), and a 100 KB package in the image.
- **Not chosen now:** the engine's own per-extension workers (ADR-0016) with a
  Linux launcher. They are the stronger model, but hless installs ~100
  providers and every Stremio request fans out to all of them; one JVM per
  extension costs gigabytes and adds cold starts to every search. See
  [Per-extension workers](#option-a-per-extension-workers-with-a-linux-launcher).
- **Main limit:** in plain Docker, `bwrap` cannot create namespaces (the default
  seccomp and AppArmor profiles and the masked `/proc` block it), so `auto`
  falls back there unless the container is started with extra
  `--security-opt`s. Debian hosts with systemd should work after
  `apt install bubblewrap` (Ubuntu 23.10+ also needs its user-namespace
  restriction lifted); not yet tried on a real host.

## 1. What exists

### 1.1 In this repository: the macOS worker model

Under `engine/src/main/kotlin/com/lagradost/macos/worker/` (ADR-0016):

| Piece | File | Platform-neutral? |
| :--- | :--- | :--- |
| Process model: one worker JVM per installation (`daemon.jar --worker`), runtime seam `WorkerExtensionRuntime`, `RemoteProvider` stubs on the control plane | `WorkerRuntime.kt`, `WorkerMain.kt` | Yes. Pure JVM. |
| Pipe IPC: length-prefixed JSON frames on stdin/stdout, request multiplexing, cancel, deadlines, kill on expiry, worker-initiated `solve`/`extract`/`webView` | `WorkerProtocol.kt`, `WorkerClient.kt`, `FrameWriter.kt` | Yes. |
| Worker "credentials": nothing on argv; egress proxy username/password sent in the `INIT` frame; environment rebuilt from scratch (`isolatedEnvironment`: `HOME`, `TMPDIR`, `PATH`, `LANG`) | `WorkerLauncher.environment`, `WorkerEgress.kt` | Yes. |
| Admission: `WorkerPool` (8 running + 4 overflow, LRU idle stop after 5 min, restart when idle RSS > 256 MB, crash budget 3/h → quarantine, capacity wait 10 s) | `WorkerRuntime.kt` | Yes, except that RSS is read with `ps`. |
| Egress proxy: SOCKS5 on 127.0.0.1 with a per-engine password; resolves with the engine's DoH resolver; connects only to public addresses | `WorkerEgressProxy.kt` | Yes. |
| Launcher: JVM flags (bounded heap, C1, SerialGC, AppCDS reuse) **plus** `sandbox-exec -p <SBPL>`: read the runtime, jar and one artifact; read-write the worker home; TCP only to the proxy port; no `kern.proc` sysctls | `WorkerLauncher.kt` | The JVM half is. The `sandbox-exec` half is the only macOS-specific part (`SANDBOX_AVAILABLE` checks `os.name` = Mac). |

So the worker model needs only a Linux launcher in place of `sandbox-exec`, but
that launcher has to do two things SBPL does in one profile:

1. **Filesystem view:** a mount namespace (bubblewrap, nsjail) or Landlock.
2. **"Only the egress proxy" network rule:** SBPL allows one loopback port and
   nothing else. On Linux the equivalent is a network namespace with no
   interfaces but `lo`, plus a way to reach the engine's proxy from inside it
   (a Unix socket bind-mounted into the sandbox, relayed to TCP inside the
   worker before extension code loads), or Landlock ABI v4 `connect` rules
   (kernel 6.7+, but those cannot tell loopback from the internet: a TCP rule
   is a port, not an address).

The engine switches to workers through `LaunchOptions.isolation = "worker"`.
`Main.kt` then builds `WorkerExtensionRuntime(WorkerLauncher())` with no way to
pass another launcher, and `WorkerLauncher` is a final class whose `command()`
emits `sandbox-exec`. A Linux launcher therefore needs an edit to two
upstream files (a launcher hook), however small.

### 1.2 Outside it

| Tool | What it does | Fit |
| :--- | :--- | :--- |
| **bubblewrap** (`bwrap`) | Unprivileged namespaces (user, mount, PID, IPC, UTS, net, cgroup); builds the filesystem view from explicit binds; `--new-session`; `--disable-userns` (0.8+); optional seccomp from an fd. What Flatpak uses. | Good. ~60 KB binary, packaged everywhere (Debian `bubblewrap`), no daemon, no setuid. Needs unprivileged user namespaces. |
| **nsjail** | Namespaces + cgroups + seccomp-bpf (Kafel) + rlimits, protobuf config. | Stronger knobs (cgroup memory limit, seccomp policy language), but heavier: protobuf/libnl deps, ~1–2 MB, Debian package only since bookworm, same namespace requirements as bwrap. |
| **firejail** | setuid-root sandbox with many profiles. | Poor: setuid root adds privilege-escalation surface (history of CVEs), aimed at desktop apps; does not run unprivileged in containers. |
| **minijail** | ChromeOS sandbox (namespaces, seccomp, caps). | Little packaging outside ChromeOS/Android; same namespace requirements. |
| **Landlock** | Unprivileged LSM, kernel 5.13+: per-process filesystem allow-list; TCP bind/connect by port from 6.7; ptrace scoping (a sandboxed process cannot read `/proc/<pid>/environ` or memory of a process outside its domain). Works without user namespaces, so in default Docker (Docker 23+ allows the syscalls). | Attractive for Docker, but needs a **native helper**: `landlock_restrict_self` applies to the calling thread only, and the JVM has many threads before `main`, so the JVM cannot restrict itself reliably. Options: a ~80-line C helper built in the image, `setpriv --landlock-*` (util-linux 2.40+, not in the Ubuntu 24.04 base of `eclipse-temurin:17`), or a JDK 17 incubator-FFI launcher that calls `execve` from the restricted thread (fragile, and the incubator API is gone in newer JDKs). No network-by-address control. |
| **seccomp-bpf** | Syscall filter. | A complement, not a sandbox: it cannot express "these files" or "this address". Useful later to block `ptrace`, `keyctl`, `bpf`, nested namespaces (bwrap can load a filter). |
| **gVisor** (`runsc`) | User-space kernel as a container runtime. | Wrong level: it isolates the whole container from the host, not extensions from the addon inside it. Could run one engine container per host, but that is an operator choice, not something hless can ship. Worth recommending to operators separately. |
| **Separate user** | Run the engine as another uid (`hless-engine`). Another uid cannot read the addon's `/proc/<pid>/environ` or memory, nor its 0700 files. | Works in default Docker when the entrypoint starts as root (`setpriv` needs only container root's `CAP_SETUID`). But the addon itself drops to `hless` and can no longer start a process as another user, so either the shell entrypoint supervises two processes (fragile lifecycle in `sh`) or the addon keeps `CAP_SETUID` (an internet-facing process able to become any uid). It also needs a data-layout change: today the engine's root is `/data` and the addon's data is `/data/hless`, and the engine `chmod 700`s `/data` at start, which would lock the addon out. A migration of existing volumes. |
| **systemd** (`DynamicUser=`, `systemd-run -p …`) | Per-unit sandboxing: `ProtectSystem=strict`, `ReadWritePaths=`, `PrivateUsers=`, `RestrictAddressFamilies=`, `IPAddressDeny=`, a throw-away uid. | Excellent on a systemd host (and needs no code if the engine is its own unit), but absent in containers, and starting it per process needs D-Bus and privileges. Documented as an option for host installs (two units sharing a token via `LoadCredential=`). |
| **JVM-level** | `SecurityManager` | Deprecated for removal in JDK 17 (JEP 411), permanently disabled in JDK 24 (JEP 486). Extensions use reflection, Kotlin coroutines and OkHttp in ways a policy would have to allow wholesale, and anything in-process can reflect into `System.getenv()` and the addon's objects. Separate class loaders do not stop that either. Not a boundary. |

## 2. How heavy each option is

Figures marked ≈ are estimates from the worker flags in `WorkerLauncher`
(C1 only, SerialGC, `-Xms16m`) and the README's "500 MB with 100 providers",
not measurements; Docker is not available on the machine this was written on.

### 2.1 Image size and dependencies

| Option | Adds to the image |
| :--- | :--- |
| bwrap | `bubblewrap` package, ≈100 KB (libcap and libselinux are already in the Ubuntu base). |
| nsjail | ≈1–2 MB with protobuf and libnl. |
| Landlock helper | A static C binary (≈20 KB) and a compiler stage in the Dockerfile; or nothing with a new enough `setpriv`. |
| Separate user | Nothing (`setpriv` is already used). |
| gVisor | Nothing in the image; `runsc` on the host. |

### 2.2 Unprivileged Docker and a plain Debian systemd host

| Option | Default `docker run` | Debian 12/13 + systemd |
| :--- | :--- | :--- |
| bwrap / nsjail / minijail | **No.** Docker's default seccomp profile refuses `unshare`/`clone` with namespace flags without `CAP_SYS_ADMIN`; the `docker-default` AppArmor profile refuses `mount`; and the kernel refuses a new `/proc` while Docker masks parts of the existing one. Needs `--security-opt seccomp=unconfined --security-opt apparmor=unconfined --security-opt systempaths=unconfined` (or a custom seccomp profile allowing those syscalls). On Ubuntu 23.10+ hosts also `sysctl kernel.apparmor_restrict_unprivileged_userns=0`. These options widen the container's own kernel surface; it is a trade. Rootless Podman: untested. | **Yes** after `apt install bubblewrap`: Debian enables unprivileged user namespaces; the README unit's `NoNewPrivileges=`, `ProtectSystem=`, `ProtectHome=` and `PrivateTmp=` do not block it (`RestrictNamespaces=` would). |
| Landlock | **Yes** (kernel ≥5.13, Docker ≥23). | Yes (Debian 12 kernel 6.1: filesystem rules; network rules need 6.7+). |
| Separate user | **Yes** when started as root (the image default); not with `docker run --user` or Kubernetes `runAsNonRoot`. | Needs a root launcher or two units. |
| systemd sandboxing | n/a | Yes. |
| gVisor | Needs host runtime configuration. | n/a |

### 2.3 Memory and start-up

| Layout | Memory | Start-up |
| :--- | :--- | :--- |
| Today (one JVM) | ≈500 MB container for 100 providers. | Engine ready after restoring extensions. |
| **One sandboxed engine child** (recommended) | One more JVM baseline: ≈60–100 MB resident (code cache, metaspace for Ktor/Netty classes, thread stacks). Extensions' memory moves to the child; it does not double. | +≈0.5–1 s (second JVM; bwrap itself is ≈5 ms). |
| Per-extension workers | ≈50–80 MB per worker JVM (`-Xms16m`, up to `-Xmx256m`, idle restart at 256 MB RSS). With `WorkerPool.maxRunning = 8 (+4)`, ≈0.6–1 GB with the pool full; without the cap 100 providers would need 5–8 GB. | Each cold worker: JVM start + loading the `.cs3` + `INIT`, ≈1–2 s with the AppCDS archive the macOS app ships, more without it (the image has none today). |

### 2.4 Latency on search and links

- **Engine child:** none. hless already reaches the engine over
  `http://127.0.0.1:<port>` with a bearer token (`OkHttpEngineClient`); after
  the split that socket simply crosses a process boundary instead of staying in
  one process. Extension HTTP traffic is unchanged.
- **Per-extension workers:** every call adds a pipe hop (sub-millisecond)
  and DTO re-sanitising, which is negligible, but the pool is the problem.
  hless sends **every** stream request to every installed provider at once
  (up to 150 at once, `MAX_RUNNING` in `StreamServiceImpl`). With a cap of 12
  running workers and 100 providers, almost every search waits for capacity
  (`capacityWaitMs` = 10 s, close to `HLESS_DEADLINE_MS` = 15 s) and evicts
  idle workers that the next search then cold-starts again. Raising the cap
  turns the latency problem back into the memory problem above.

### 2.5 Code size and upstream syncs

| Option | hless code | Engine (`com.lagradost.macos`) edits |
| :--- | :--- | :--- |
| **Engine child in bwrap** | ≈320 lines (`EngineSandbox.kt`, `EngineMain.kt`, `HlessMain` wiring), ≈25 lines in the entrypoint, tests. | **None.** The engine already runs standalone (`MainKt <port>`, token and options over stdin, exits on stdin EOF). |
| Per-extension workers + bwrap | Linux launcher ≈200 lines, Unix-socket egress relay ≈100 lines, AppCDS archive in the image build. | A launcher hook in `WorkerLauncher.kt` and `Main.kt` (≈15 lines in files upstream keeps changing: `worker/` changed in 3 upstream commits between 1.0.0 in October and November 2026), plus `WorkerPool` tuning; every weekly sync risks conflicts there. |
| Landlock helper | C helper ≈80 lines + Kotlin wiring; on its own it covers the filesystem and `/proc` of other processes, not the environment variables the child inherits (those are handled by the process split anyway). | None. |
| Separate user | Shell supervisor or `CAP_SETUID` handling, data-directory migration. | None, but the engine's `chmod 700` of its root forces a new layout. |

## 3. Recommendation

### 3.1 Run the engine as a sandboxed child process

```
 Stremio ──► hless addon JVM (uid hless)                 holds HLESS_SECRET, MediaFlow,
             │  ports 7000 (public) ──► 127.0.0.1:17171    TMDB key, /data/hless
             │  token + options over the child's stdin
             ▼
         bwrap ── engine JVM (com.lagradost.hless.EngineMainKt <port>)
                  extensions in-process (as today), PublicEgress on
                  env: HOME, PATH, LANG, TMPDIR only
                  user/PID/IPC/UTS/cgroup namespaces, new session
                  /usr, /lib*, java.home, daemon.jar, selected /etc files: read-only
                  /data: read-write, /data/hless: empty tmpfs
                  /proc: its own (sees only itself), /dev minimal, /tmp tmpfs
                  network: shared with the host/container (as today)
```

What it fixes:

| Exposure | Today | Sandboxed |
| :--- | :--- | :--- |
| `HLESS_SECRET`, MediaFlow password, TMDB key | readable (`System.getenv`, memory) | **not reachable**: empty environment; the addon's process is not in the child's PID namespace, so its `/proc/<pid>/environ` and memory cannot be opened |
| `/data/hless` (`id.key`, match cache) | readable/writable | **hidden** (tmpfs over it) |
| Other files of the `hless` user / host (`/etc/hless.env`, `/home`, `/var`, `/run` sockets such as D-Bus) | readable as the `hless` user | **not mounted**; `/etc` is an allow-list (TLS, DNS, time zone, `passwd`/`group`, `java-*`) |
| Engine token, engine state, other extensions | readable | still readable: they live in the same process; the token grants only the engine API the extension already runs in |
| Network: loopback, LAN, the addon's port | `PublicEgress` (bypassable) | unchanged: `PublicEgress`, still bypassable |

Why this over per-extension workers: it removes the secrets and the host
filesystem from reach, which is the risk the review ranked highest, at the
cost of one JVM and with no latency or upstream-merge cost. Cross-extension
isolation and hard per-extension deadlines are what workers add, and they do
not fit a host that fans every request out to ~100 providers.

### 3.2 Setting

`HLESS_SANDBOX`:

- `auto` (**default**): on a personal server (no `HLESS_SHARED`), run
  in-process without a trial or a warning. Measured on a Debian LXC (0.4.1),
  the sandbox took a server from about 200 MB to 350 MB idle, more after use
  (about 100 MB is the second JVM's loaded classes and caches and cannot be
  tuned away); that is not worth it when the only secrets at stake are the
  owner's own. On a shared server, use the sandbox when `bwrap` is installed and a trial
  run succeeds; otherwise run in-process as before and log a `WARNING` that
  says why and how to enable it. Justification: the sandbox changes nothing the
  user sees (same engine, same data directory, same network), the
  trial run catches hosts where it cannot work before anything depends on it,
  and an off-by-default protection would protect almost nobody. A host where
  the sandbox breaks a particular extension can set `off`.
- `on`: the sandbox is required; hless exits if it cannot start it (for
  operators who rely on it, like the engine's `requireSandbox`).
- `off`: today's in-process mode, no warning.

`/health` of the addon is unchanged; the startup log says `hless: engine
sandboxed (bwrap)` or the warning.

### 3.3 Fallback

When the sandbox is unavailable (`auto`), hless runs exactly as 0.3.5:
in-process engine, `PublicEgress`, non-root user, and prints

```
hless: WARNING: extensions run inside the addon process (no sandbox): <reason>. ...
```

The `<reason>` is the trial run's error (for example `bwrap: No permissions to
create a new namespace`), so a Docker user can tell it is the seccomp/AppArmor
profile.

### 3.4 Memory split

The image's launcher sizes one heap today. With the sandbox, the launcher's own
quick `bwrap` check decides the split before the JVM starts: the addon gets a
third (at least 128 MB), the engine the rest (at least 160 MB), passed as
`-Dhless.engine.heapMb`. Plan for ≈100 MB more container memory than before.

### 3.5 Next steps (not built)

1. **Network namespace for the engine** (`--unshare-net`), with the engine's
   outgoing traffic through a Unix socket relayed by the addon to the real
   network after the public-address check, and the addon reaching the engine's
   API over a second Unix socket. Closes the `PublicEgress` bypass, LAN and
   loopback access, and abstract Unix sockets. Needs the engine's HTTP client to
   use a SOCKS proxy (the worker code already does exactly this:
   `WorkerEgress`), so it would reuse `WorkerEgressProxy`.
2. **Seccomp filter** loaded by bwrap (`--seccomp`): deny `ptrace`, `bpf`,
   `keyctl`, `perf_event_open`, mount and namespace calls.
3. **Docker without `unconfined`:** ship a seccomp profile that is Docker's
   default plus the namespace syscalls bwrap needs, or a Landlock helper for
   hosts where user namespaces are off.
4. **Per-extension workers** for small installs (a handful of providers): a
   Linux `WorkerLauncher` (bwrap + the relay from step 1) behind the engine's
   existing `isolation = "worker"` switch. Needs a launcher hook upstream.

## 4. Implementation (0.4.0)

- `com.lagradost.hless.EngineSandbox`: builds the `bwrap` and `java` command
  lines (pure, unit-tested), runs the trial, starts the child with an empty
  environment, sends the token and launch options over stdin, forwards its
  output, and stops hless when the child exits (Docker or systemd restart it).
- `com.lagradost.hless.EngineMainKt`: the child's entry point; sets
  `PublicEgress` from `-Dhless.publicEgress` and calls the engine's `main`.
- `scripts/hless-entrypoint.sh`: a quick `bwrap` check decides the heap split.
- `Dockerfile`: installs `bubblewrap`.
- CI: a step that runs the image with the sandbox forced on (`HLESS_SANDBOX=on`
  and the `--security-opt`s above) and checks that the engine child has no
  `HLESS_*` variables and cannot see `/data/hless`.

Not verified on the machine this was written on (Windows, no Docker): the
sandbox itself only runs in CI and on real Linux hosts.
