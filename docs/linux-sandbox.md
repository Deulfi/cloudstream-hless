# The extension sandbox

Extensions are other people's code. Without the sandbox they run inside the addon's
own process and can read whatever it can: your settings and passwords, the addon's
data, and every file its user may open.

With the sandbox, the CloudStream engine and its extensions run in a second Java
process inside [bubblewrap](https://github.com/containers/bubblewrap). The addon talks
to it over `127.0.0.1`, as it does without the sandbox.

## What it protects

| An extension's access to | Without | With |
| :--- | :--- | :--- |
| `HLESS_SECRET`, the MediaFlow password, the TMDB key | yes | no |
| The addon's data (`hless` in the data folder) | yes | no |
| Other files on the machine | as far as the user may | only the system's programs and libraries (`/usr`), Java, the jar and a few files from `/etc` (certificates, DNS, time zone, user names), all read-only |
| Other extensions and their data | yes | yes |
| The network | public addresses; a malicious one can get around that | the same |

Extensions are not separated from each other. Every request asks all providers at
once, so a process for each of a hundred extensions would take several GB of RAM.

## Turning it on

`HLESS_SANDBOX` is one of:

- `auto` (default): on if the server is shared (`HLESS_SHARED=true`) and the sandbox
  works there. If it does not, Hless logs a warning with the reason and runs without it.
  On a personal server only your own settings are at stake, so it stays off.
- `on`: always. Hless does not start if the sandbox does not work.
- `off`: never.

bubblewrap must be installed (the Docker image has it), and the system must let a
normal user create namespaces:

- **Docker** does not by default. The [README](../README.md#security) lists the options
  it needs; they loosen the container's own isolation.
- **Ubuntu** 23.10 and later does not either, see the README for the `sysctl`.
- **systemd:** do not set `RestrictNamespaces=` in the unit.

## Memory

The second Java process takes about 150 MB more RAM. The start script gives a third of
the heap to the addon (at least 128 MB) and the rest to the engine (at least 160 MB).
`HLESS_ENGINE_HEAP_MB` sets the engine's part.

## What the log says

- `engine sandboxed`: it is on.
- `nested user namespaces allowed`, after that: an extension could create namespaces of
  its own, which gives it more of the kernel to attack. The table above still holds.
  bubblewrap older than 0.8 cannot forbid it, nor can any version where `/proc/sys` is
  read-only, as in a Proxmox container.
- `extensions run inside the addon process (no sandbox)`: `auto` could not turn it on.
  The reason follows.

The code is in
[EngineSandbox.kt](../engine/src/main/kotlin/com/lagradost/hless/EngineSandbox.kt). CI
starts the image with the sandbox on and checks that the engine sees neither the
settings nor the addon's data.
