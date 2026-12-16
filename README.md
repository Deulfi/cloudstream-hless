# cloudstream-hless

Hless is a [Stremio](https://www.stremio.com/) addon you host yourself. It gets
its streams from [CloudStream](https://github.com/recloudstream/cloudstream)
extensions, which each search one or more sites, called providers. Open a movie
or an episode in Stremio, and Hless asks all of them and lists what they find.

- Movies, series and anime. Titles from the Anime Kitsu addon work too.
- The list shows the resolution, language and provider of each stream, and its
  size, bitrate and subtitles where known.
- Providers with a home page show up in Stremio as catalogs you can browse and
  search.
- Languages, resolution, providers, hosters and sorting are set on a web page.
  The choices are saved in the addon link, so everyone can have their own.
- Direct video links only. Torrents are skipped.

Hless comes without any extensions. You need the address of at least one
CloudStream extension repository (see [DISCLAIMER.md](DISCLAIMER.md)).

This is a "works for me" project with minimal maintenance. Issues may go
unanswered; pull requests and forks are welcome.

## Quick start

You need Docker and some RAM: about 500 MB with 100 providers. The image is for
x86-64 (amd64) only. No Docker? See [Without Docker](#without-docker).

```bash
docker run -d --name hless --restart unless-stopped \
  -p 7000:7000 -v hless-data:/data \
  -e HLESS_REPOS=https://example.org/repo.json \
  -e HLESS_LANGS=en \
  ghcr.io/deulfi/cloudstream-hless:latest
```

`HLESS_REPOS` takes the address of the repository's `repo.json`, its
`cloudstreamrepo://` link or its short code. Separate several with commas.

Then open the configuration page at `http://<server>:7000/`. The first start
installs the extensions, which can take a minute or two (`docker logs -f hless`
shows the progress). Reload the page until the providers are listed, choose your
settings, and install the link at the bottom in Stremio.

The first time you open a title, Hless waits up to 15 seconds for the providers.
Slower ones keep searching in the background, and the last row of the list says
so. Open the title again to see what they found.

To change a setting, remove the container and run the command again with the new
value. To update, pull the new image first. The extensions stay in the
`hless-data` volume.

### HTTPS

Stremio only installs addons over HTTPS, except from `127.0.0.1`. If Stremio runs
on the same machine as Hless, open the page as `http://127.0.0.1:7000/` and you
are done.

For a TV, a phone or another computer, put a reverse proxy with a certificate
(Caddy, Traefik, nginx) in front of port 7000 and set `HLESS_PUBLIC_URL` to its
address, such as `https://hless.example.org`.

If that address can be reached from the internet, also set `HLESS_SECRET` to a
long string of random letters and digits. Everything then moves to
`https://hless.example.org/<secret>/`, and only people with the link can use it.

## Optional services

- [MediaFlow Proxy](https://github.com/mhdzumair/mediaflow-proxy): many streams
  need special request headers, which not every Stremio app can send. MediaFlow
  adds them. Set `HLESS_MEDIAFLOW_URL` and `HLESS_MEDIAFLOW_PASSWORD`. The player
  connects to this address too, so it must be reachable from there.
- [FlareSolverr](https://github.com/FlareSolverr/FlareSolverr) or a compatible
  service such as [Byparr](https://github.com/ThePhaseless/Byparr): gets
  extensions past Cloudflare checks. Set `HLESS_SOLVER_URL`, e.g.
  `http://192.168.1.10:8191`.
- [TMDB](https://developer.themoviedb.org/docs/getting-started): with an API key,
  Hless also searches for titles by their names in the languages from
  `HLESS_LANGS`. Useful if your extensions are not in English. Set
  `HLESS_TMDB_KEY`.

## Settings

Settings are environment variables. Languages, resolution, sorting and the like
are only defaults; the configuration page can change them for each link.

| Variable | Default | Meaning |
| :--- | :--- | :--- |
| `HLESS_REPOS` | none | Extension repositories. Removing one later does not uninstall its extensions. |
| `HLESS_PLUGINS` | `*` | Extensions to install, by internal name, comma-separated. `*` installs all of them. |
| `HLESS_LANGS` | `en` | Preferred languages, e.g. `de,en`. Others are listed last. |
| `HLESS_MIN_QUALITY`, `HLESS_MAX_QUALITY` | `0` | Resolution range, e.g. `720` and `1080`. `0` is no limit. Streams of unknown resolution are always listed. |
| `HLESS_PROVIDERS_DENY` | none | Providers never to use, by name. |
| `HLESS_PUBLIC_URL` | none | The address people use, see [HTTPS](#https). |
| `HLESS_SECRET` | none | Puts everything under `/<secret>/`, see [HTTPS](#https). |
| `HLESS_SHARED` | `false` | Set to `true` if others use the server too, see [Sharing your server](#sharing-your-server). |
| `HLESS_HEAP_MB` | 60 % of the container's RAM | Upper limit for the Java heap, in MB. |

<details>
<summary>All other settings</summary>

| Variable | Default | Meaning |
| :--- | :--- | :--- |
| `HLESS_PROVIDERS_ALLOW` | none | Use only these providers. |
| `HLESS_PROVIDERS_FIRST` | none | List these providers first. |
| `HLESS_SORT` | `lang` | Sort by `lang`, `quality`, `provider` or `size`. |
| `HLESS_MAX_PER_PROVIDER` | `6` | Streams listed per provider. |
| `HLESS_MAX_STREAMS` | `40` | Streams listed in total. |
| `HLESS_VARIANTS` | `fold` | `fold` lists a stream with several resolutions once, `all` lists each resolution. |
| `HLESS_ANIME_AUDIO` | `sub` | `sub` or `dub`, for titles from Anime Kitsu. |
| `HLESS_LABEL` | `大 Hless` | First line of every stream in the list, at most 20 characters. |
| `HLESS_FLAGS` | `emoji` | How languages are shown: `emoji`, `code` or `none`. |
| `HLESS_ICONS` | `true` | Icons in the list. |
| `HLESS_HINT` | `true` | The last row that says when results are still loading or were filtered out. |
| `HLESS_DEADLINE_MS` | `15000` | Longest wait for the providers. The configuration page offers a shorter and a longer one. |
| `HLESS_EMPTY_WAIT_MS` | `10000` | How much longer to wait if nothing was found by then. |
| `HLESS_MIN_WAIT_MS` | `4000` | Shortest wait while providers are still searching. |
| `HLESS_QUIET_MS` | `2000` | After that, the list goes out once nothing new has come in for this long. |
| `HLESS_MEDIAFLOW_URL`, `HLESS_MEDIAFLOW_PASSWORD` | none | See [Optional services](#optional-services). |
| `HLESS_MEDIAFLOW_ENCRYPT` | `true` | Give players encrypted MediaFlow links that expire after 12 hours instead of links with the password in them. |
| `HLESS_SOLVER_URL` | none | See [Optional services](#optional-services). |
| `HLESS_SOLVER_TIMEOUT_MS` | `60000` | Longest time for one Cloudflare check. |
| `HLESS_SOLVER_COOLDOWN_MS` | `600000` | How long to leave a site alone after a failed check. Each further failure doubles it, up to two hours. |
| `HLESS_SOLVER_CONCURRENCY` | `0` | Checks at the same time. `0` uses the solver's own limit. |
| `HLESS_TMDB_KEY` | none | See [Optional services](#optional-services). |
| `HLESS_RATE_LIMIT` | `0`, shared: `30` | Stream requests per minute for each address, ten times that for catalogs. `0` is no limit. |
| `HLESS_TRUSTED_PROXIES` | `127.0.0.0/8,::1` | Reverse proxies whose `X-Forwarded-*` headers are believed: addresses, ranges like `172.18.0.0/16`, or `private` for all private addresses. |
| `HLESS_EXTENSION_UPDATES` | `true` | Update installed extensions automatically. |
| `HLESS_EXTENSIONS_LAN` | `false` | Let extensions reach your local network, e.g. a media server at home. |
| `HLESS_SANDBOX` | `auto` | Run the extensions in a sandbox: `on`, `off`, or `auto` (only on a shared server, if it works there). See [Security](#security). |
| `HLESS_HEAP_PERCENT` | `60` | Share of the RAM for the Java heap when `HLESS_HEAP_MB` is not set. |
| `HLESS_ENGINE_HEAP_MB` | two thirds of the heap | The part of the heap for the extensions when they run in the sandbox. |
| `HLESS_RUN_AS_ROOT` | `false` | The container switches to a normal user at start. `true` stays root. |
| `HLESS_PORT` | `7000` | Port of the addon. |
| `HLESS_NAME` | `Hless` | Name shown in Stremio. Another name also gives the addon its own id, so a second install can be added next to the first. |
| `HLESS_ENGINE_PORT` | `17171` | Internal port, only open on `127.0.0.1`. |

</details>

## Sharing your server

Everyone makes their own link on the configuration page. Before you let others in:

- Set `HLESS_SECRET`. Without it, anyone who finds the server can use it.
- Set `HLESS_SHARED=true`. The configuration page then hides the search
  statistics, which hint at what others watch, and each address gets 30 stream
  requests a minute.
- If you use a reverse proxy, set `HLESS_TRUSTED_PROXIES` to its address (the log
  names it). Otherwise all users count as one address and share that limit.
- If you set up MediaFlow, everyone's streams use your bandwidth. Others never
  see its password, and they can enter a MediaFlow of their own instead.

## Security

Extensions are other people's code running on your server, and they update
themselves. Only add repositories you trust. `HLESS_EXTENSION_UPDATES=false`
turns the updates off.

Hless keeps extensions from connecting to your local network, but a malicious one
could get around that. With `HLESS_SANDBOX=on` they run in a
[bubblewrap](https://github.com/containers/bubblewrap) sandbox, where they cannot
see your settings, passwords or other files. It needs about 150 MB more RAM. In
Docker it only starts with these options, which loosen the container's own
isolation:

```bash
--security-opt seccomp=unconfined --security-opt apparmor=unconfined --security-opt systempaths=unconfined
```

On an Ubuntu host (23.10 or later), also run
`sudo sysctl kernel.apparmor_restrict_unprivileged_userns=0`. The details are in
[docs/linux-sandbox.md](docs/linux-sandbox.md).

Keep your addon link to yourself. It contains the server's secret and, if you
entered your own MediaFlow, its password. Reverse proxy logs record it too.

## Troubleshooting

**Stremio does not install the link.** It needs [HTTPS](#https).

**The configuration page lists no providers.** The extensions are still being
installed, or the repository address is wrong. `docker logs hless` tells you which.

**Streams are listed but do not play.** Set up [MediaFlow](#optional-services). If
it is always the same hoster, switch it off on the configuration page.

**The list is slow or short.** Open the title again after a few seconds. If that
does not help, your DNS server may be limiting requests: Hless looks up dozens of
names at once, and AdGuard Home, for example, allows 20 per second by default.
Exempt the server from the limit.

**New extensions have no catalog in Stremio.** Stremio keeps the catalogs from when
the addon was installed. Install the link again.

## Without Docker

Hless runs on Linux with Java 17. Newer versions do not work. Debian 12 and
Ubuntu 24.04 have it as a package; on Debian 13, install
[Temurin 17](https://adoptium.net/installation/linux/) instead.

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
| `library/` | The CloudStream API that extensions are built against, kept as upstream has it |

## License

GPLv3, see [LICENSE](LICENSE). Hless is a fork of
[CloudStream for macOS](https://github.com/krishnasinghrao/cloudstream-macos),
reduced to its extension engine, with the Stremio addon built on top.
