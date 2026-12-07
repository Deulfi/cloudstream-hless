# Open issues

Left over from the efficiency review of 2026-12-07. Roughly in order of benefit.

## Stream lists

- [ ] **Show links as they are found.** The addon waits until a provider's slowest hoster is
      done (up to 25 s). The engine's `/links/stream` delivers each link as it is found;
      `StreamServiceImpl.runProvider` could publish them one by one.
- [ ] **Next-episode preload is mostly wasted.** The result lives 5 minutes (`TASK_TTL`; the
      engine's links 3), long before the episode ends. Either preload later or preload only
      the page (details), not the links. Check whether Stremio itself asks for the next
      episode: that request then preloads the one after it, too.
- [ ] **Abandoned details and home page calls keep running in the engine.** `/details` and
      `/home` are not wrapped in `withConnectionCancellation`. (Searches and links are fine.)
      Needs a change in the synced engine code.
- [ ] **Known matches queue for a search place.** `gated { resolveData(...) }` also holds the
      search gate for a cached match and its details call.

## Sites (seen on the test server)

- [ ] Aniworld and Welt searches fail every time with `network_failure`, SpiegelTv and
      PlutoTV often. Before, this looked like "not found".
- [ ] KinoKing finds nearly every film but rarely delivers links for it (`provider_no_data`);
      series work at times.
- [ ] Serienstream: no links on 2026-12-07 after some test runs (`provider_no_data`; 0.4.4 too).
      Perhaps the site limits repeated requests.
- [ ] The PlutoTV catalogs always fail.

## Small

- [ ] The engine's connection pool keeps 5 idle connections for all extensions together
      (meant for one process per extension), so they reconnect often. Cost not measured.
- [ ] Several Cloudflare challenges for the same host are solved one by one, and the cookies
      are kept only 5 minutes.
- [ ] MediaFlow: one request per link to seal its URL.
- [ ] `client.providers()` is fetched for every stream request, although `AddonServer` has a
      `ProviderCache`; the statistics are parsed again inside the sort (`order`).
