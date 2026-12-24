# cloudstream-hless

Hless is a self-hosted [Stremio](https://www.stremio.com/) addon that uses
[CloudStream](https://github.com/recloudstream/cloudstream) extensions. When you
open a movie or an episode, it searches the sites your extensions support (called
providers) and lists the streams it finds.

- Movies, series and anime, including titles from the Anime Kitsu addon
- Resolution, language, provider, size, bitrate and subtitles in the list, as far
  as they are known
- Catalogs in Stremio to browse and search, from providers with a home page
- A web page to set languages, resolution, providers, hosters and sorting. The
  settings are saved in the addon link, so each user can have different ones.
- Direct video links only, no torrents

Extensions are not included. You need the address of at least one CloudStream
extension repository (see [DISCLAIMER.md](DISCLAIMER.md)).

This is a "works for me" project with minimal maintenance. Issues may go
unanswered. Pull requests and forks are welcome.

## Quick start

You need Docker on an x86-64 machine, or you can install Hless
[without Docker](#without-docker). It uses about 500 MB of RAM with 100 providers.

```bash
docker run -d --name hless --restart unless-stopped \
  -p 7000:7000 -v hless-data:/data \
  -e HLESS_REPOS=https://example.org/repo.json \
  -e HLESS_LANGS=en \
  ghcr.io/deulfi/cloudstream-hless:latest
```

`HLESS_REPOS` takes the address of a repository's `repo.json`, its
`cloudstreamrepo://` link or its short code. Separate several with commas.
`HLESS_LANGS` lists the languages you want, e.g. `de,en`. Streams in other
languages are left out.

1. Open `http://<server>:7000/`. The first start installs the extensions, which
   can take a minute or two (`docker logs -f hless` shows the progress). Reload the
   page until it lists the providers.
2. Choose your settings.
3. Click **Open in Stremio** at the bottom of the page, or copy the link into
   Stremio's addon search box.

The first time you open a title, the list can take 15 seconds. If its last row says
that providers are still loading, open the title again a few seconds later.

To change a setting, remove the container and start it again with the new value. To
update, pull the new image first. The extensions stay in the `hless-data` volume.

### HTTPS

Stremio only installs addons over HTTPS, except from `127.0.0.1`. If Stremio runs
on the same machine as Hless, use `http://127.0.0.1:7000/` and skip this section.

For other devices, put a reverse proxy with a certificate (Caddy, Traefik, nginx)
in front of port 7000 and set `HLESS_PUBLIC_URL` to its address, e.g.
`https://hless.example.org`.

If the server can be reached from the internet, also set `HLESS_SECRET` to a long
string of random letters and digits. The addon then only answers at
`https://hless.example.org/<secret>/`.

## Optional services

- [MediaFlow Proxy](https://github.com/mhdzumair/mediaflow-proxy) sends the request
  headers that many streams need and some Stremio apps cannot send. Set
  `HLESS_MEDIAFLOW_URL` and `HLESS_MEDIAFLOW_PASSWORD`. The device that plays the
  stream must be able to reach this address too.
- [FlareSolverr](https://github.com/FlareSolverr/FlareSolverr) or a compatible
  service such as [Byparr](https://github.com/ThePhaseless/Byparr) gets extensions
  past Cloudflare checks. Set `HLESS_SOLVER_URL`, e.g. `http://192.168.1.10:8191`.
- With a [TMDB](https://developer.themoviedb.org/docs/getting-started) API key in
  `HLESS_TMDB_KEY`, Hless also searches for the translated titles in the languages
  from `HLESS_LANGS`. This helps if your extensions are not in English.

## Settings

Settings are environment variables. The ones for languages, resolution and sorting
are defaults that each user can change on the configuration page.

| Variable | Default | Meaning |
| :--- | :--- | :--- |
| `HLESS_REPOS` | none | Extension repositories, comma-separated. Removing one later does not uninstall its extensions. |
| `HLESS_PLUGINS` | `*` | Internal names of the extensions to install, comma-separated. `*` installs all of them. |
| `HLESS_LANGS` | all | The languages you want, the most important first, e.g. `de,en`. Streams in other languages are left out. |
| `HLESS_MIN_QUALITY`, `HLESS_MAX_QUALITY` | `0` | Lowest and highest resolution, e.g. `720` and `1080`. `0` is no limit. Streams of unknown resolution are always listed. |
| `HLESS_PROVIDERS_DENY` | none | Names of providers that are never used. |
| `HLESS_PUBLIC_URL` | none | Public address of the addon, see [HTTPS](#https). |
| `HLESS_SECRET` | none | Puts everything under `/<secret>/`, see [HTTPS](#https). |
| `HLESS_SHARED` | `false` | `true` if other people use the server too, see [Sharing your server](#sharing-your-server). |
| `HLESS_HEAP_MB` | 60 % of the container's RAM | Upper limit for the Java heap, in MB. |

<details>
<summary>All other settings</summary>

| Variable | Default | Meaning |
| :--- | :--- | :--- |
| `HLESS_PROVIDERS_ALLOW` | none | Use only these providers. |
| `HLESS_PROVIDERS_FIRST` | none | List these providers first. |
| `HLESS_SORT` | `lang` | Sort by `lang`, `quality`, `provider` or `size`. |
| `HLESS_MAX_PER_PROVIDER` | `6` | Most streams listed per provider. `0` is no limit. |
| `HLESS_MAX_STREAMS` | `40` | Most streams listed in total. `0` is no limit. |
| `HLESS_VARIANTS` | `fold` | `fold` lists a stream with several resolutions once, `all` lists each resolution. |
| `HLESS_ANIME_AUDIO` | `sub` | `sub` or `dub`, for titles from Anime Kitsu. |
| `HLESS_LABEL` | `大 Hless` | First line of every stream in the list, at most 20 characters. |
| `HLESS_FLAGS` | `emoji` | How languages are shown: `emoji`, `code` or `none`. |
| `HLESS_ICONS` | `true` | Icons in the list. |
| `HLESS_HINT` | `true` | A last row that says if results are still loading or were filtered out. |
| `HLESS_DEADLINE_MS` | `15000` | Longest wait for the providers. The configuration page offers a shorter and a longer one. |
| `HLESS_EMPTY_WAIT_MS` | `10000` | Extra wait if nothing was found by then. |
| `HLESS_MIN_WAIT_MS` | `4000` | Shortest wait while providers are still searching. |
| `HLESS_QUIET_MS` | `2000` | After the shortest wait, the list is sent once nothing new has come in for this long. |
| `HLESS_MEDIAFLOW_URL`, `HLESS_MEDIAFLOW_PASSWORD` | none | Address and password of your [MediaFlow Proxy](#optional-services). |
| `HLESS_MEDIAFLOW_ENCRYPT` | `true` | Give players encrypted MediaFlow links that expire after 12 hours instead of links with the password in them. |
| `HLESS_SOLVER_URL` | none | Address of your [Cloudflare solver](#optional-services). |
| `HLESS_SOLVER_TIMEOUT_MS` | `60000` | Longest time for one Cloudflare check. |
| `HLESS_SOLVER_COOLDOWN_MS` | `600000` | How long to leave a site alone after a failed check. Each further failure doubles it, up to two hours. |
| `HLESS_SOLVER_CONCURRENCY` | `0` | Checks at the same time. `0` uses the solver's own limit. |
| `HLESS_TMDB_KEY` | none | [TMDB](#optional-services) API key. |
| `HLESS_RATE_LIMIT` | `0`, shared: `30` | Stream requests per minute for each IP address, ten times that for catalogs. `0` is no limit. |
| `HLESS_TRUSTED_PROXIES` | `127.0.0.0/8,::1` | Reverse proxies whose `X-Forwarded-*` headers are trusted: addresses, ranges like `172.18.0.0/16`, or `private` for all private addresses. |
| `HLESS_EXTENSION_UPDATES` | `true` | Update installed extensions automatically. |
| `HLESS_EXTENSIONS_LAN` | `false` | Let extensions reach your local network, e.g. a media server at home. |
| `HLESS_SANDBOX` | `auto` | Run the extensions in a sandbox: `on`, `off`, or `auto` (only on a shared server, if it works there). See [Security](#security). |
| `HLESS_HEAP_PERCENT` | `60` | Share of the RAM for the Java heap when `HLESS_HEAP_MB` is not set. |
| `HLESS_ENGINE_HEAP_MB` | two thirds of the heap | The part of the heap for the extensions when they run in the sandbox. |
| `HLESS_RUN_AS_ROOT` | `false` | The container switches to a normal user at start. `true` stays root. |
| `HLESS_PORT` | `7000` | Port of the addon. |
| `HLESS_NAME` | `Hless` | Name shown in Stremio, e.g. to tell a second install apart. |
| `HLESS_ENGINE_PORT` | `17171` | Internal port, only open on `127.0.0.1`. |

</details>

## Sharing your server

Everyone makes their own link on the configuration page. Before you share the
address:

- Set `HLESS_SECRET`. Without it, anyone who finds the server can use it.
- Set `HLESS_SHARED=true`. This hides the search statistics on the configuration page
  and limits each IP address to 30 stream requests a minute.
- If you use a reverse proxy, set `HLESS_TRUSTED_PROXIES` to its address, which you
  can find in the log. Otherwise all users share one limit.
- If you use MediaFlow, all streams go through your internet connection. Other users
  cannot see its password and can enter their own MediaFlow.

## Security

Extensions are third-party code that runs on your server and updates itself. Only add
repositories you trust. `HLESS_EXTENSION_UPDATES=false` turns off the updates.

Hless does not let extensions connect to your local network, but a malicious one could
get around that. With `HLESS_SANDBOX=on`, extensions run in a
[bubblewrap](https://github.com/containers/bubblewrap) sandbox and cannot read your
settings, passwords or other files. This takes about 150 MB more RAM. In Docker it
only works with these options, which weaken the container's own isolation:

```bash
--security-opt seccomp=unconfined --security-opt apparmor=unconfined --security-opt systempaths=unconfined
```

On an Ubuntu host (23.10 or later), also run
`sudo sysctl kernel.apparmor_restrict_unprivileged_userns=0`. See
[docs/linux-sandbox.md](docs/linux-sandbox.md) for details.

Do not share your own addon link. It contains the server's secret and, if you entered
your own MediaFlow, its password. The logs of your reverse proxy contain it too.

## Troubleshooting

**Stremio does not install the link.** The addon needs [HTTPS](#https).

**The configuration page lists no providers.** Either the extensions are still being
installed or the repository address is wrong. Check `docker logs hless`.

**A stream does not play.** Set up [MediaFlow](#optional-services). If only one hoster
is affected, turn it off on the configuration page.

**The list is slow or short.** Open the title again after a few seconds. If that does
not help, check if your DNS server limits requests. Hless looks up dozens of names at
once, and AdGuard Home only allows 20 per second by default. Add an exception for the
server.

**New extensions have no catalog in Stremio.** Install the link again. Stremio only
reads the catalogs when an addon is installed.

## Without Docker

Hless needs Linux and Java 17. Newer versions of Java do not work. Debian 12 and
Ubuntu 24.04 have a package for it. On Debian 13, install
[Temurin 17](https://adoptium.net/installation/linux/).

<details>
<summary>Install as a systemd service on Debian or Ubuntu</summary>

```bash
sudo apt-get update
sudo apt-get install -y git openjdk-17-jdk-headless bubblewrap

# build
git clone --depth 1 https://github.com/Deulfi/cloudstream-hless.git ~/hless-src
cd ~/hless-src
./gradlew :engine:jar

# install
sudo useradd --system --home-dir /var/lib/hless --create-home hless
sudo install -d /opt/hless
sudo install -m 644 engine/build/libs/daemon.jar /opt/hless/daemon.jar
sudo install -m 755 scripts/hless-entrypoint.sh /opt/hless/hless-entrypoint.sh

# settings: edit this file later, then `sudo systemctl restart hless`
sudo tee /etc/hless.env >/dev/null <<'ENV'
HLESS_DATA=/var/lib/hless
HLESS_JAR=/opt/hless/daemon.jar
HLESS_HEAP_MB=768
HLESS_REPOS=https://example.org/repo.json
HLESS_LANGS=en
ENV
sudo chgrp hless /etc/hless.env && sudo chmod 640 /etc/hless.env

sudo tee /etc/systemd/system/hless.service >/dev/null <<'UNIT'
[Unit]
Description=Hless Stremio addon
After=network-online.target
Wants=network-online.target

[Service]
User=hless
EnvironmentFile=/etc/hless.env
ExecStart=/bin/sh /opt/hless/hless-entrypoint.sh com.lagradost.hless.HlessMainKt
Restart=on-failure
# Do not add RestrictNamespaces=: the extension sandbox would not start.
NoNewPrivileges=yes
PrivateTmp=yes
ProtectSystem=full
ProtectHome=yes

[Install]
WantedBy=multi-user.target
UNIT

sudo systemctl daemon-reload
sudo systemctl enable --now hless
journalctl -u hless -f   # wait for "engine ready"
```

To update, run `git pull && ./gradlew :engine:jar` in `~/hless-src`, install the
jar and the script again as above, and restart the service.

</details>

## Development

With JDK 17, this runs the addon's tests and builds `engine/build/libs/daemon.jar`:

```bash
./gradlew :engine:test --tests 'com.lagradost.hless.*' :engine:jar
```

`docker build -t hless .` then packs the jar into an image.

| Path | What it is |
| :--- | :--- |
| `engine/src/main/kotlin/com/lagradost/hless/` | The Stremio addon |
| `engine/` | Loads the extensions and runs their searches ([HTTP API](docs/ipc-api.md)) |
| `library/` | The CloudStream API for the extensions, unchanged from upstream |

## License

GPLv3, see [LICENSE](LICENSE). Hless is a fork of
[CloudStream for macOS](https://github.com/krishnasinghrao/cloudstream-macos). It
keeps the extension engine and adds the Stremio addon.
