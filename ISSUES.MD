# Open issues

## Sites (checked 2026-12-07; nothing hless can fix)

The extensions come from [GermanProviders](https://github.com/Bnyro/GermanProviders). Providers
that keep failing are asked last and not waited for.

- [ ] Aniworld: the site was rebuilt and the old search address is gone. A rewrite is waiting
      there as pull request 33; hless installs it by itself once it is released.
- [ ] Serienstream: delivers for a while, then stops forwarding to the hosters and hands over
      to its own web page, which carries a captcha (Turnstile). Probably after too many requests.
- [ ] PlutoTV (search and catalogs) and SpiegelTv: the sites' answers lack fields the
      extensions insist on.
- [ ] Welt: the site refuses the search (403).
- [ ] KinoKing: lists films but mostly has no links for them.

## Decided against (2026-12-07)

- Sealing all MediaFlow URLs with one request: they are sealed in parallel and remembered for
  6 hours, so there is little to gain.
- Caching the provider list for stream requests: a whole cached answer takes 13-25 ms.
