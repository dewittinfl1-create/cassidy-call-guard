# Cassidy Call Guard

**A spam-call blocker that keeps your number private.** Cassidy Call Guard
uses Android's official call-screening role to reject known spam numbers,
silence unknown robocallers, and always let your contacts through — with a
plain-language log of every decision it makes.

Built by [DeWitt Digital & Creative Services](https://github.com/dewittinfl1-create).

## How it decides

Every incoming call is checked in this order:

1. **Your blocklist** — rejected.
2. **Your allowlist** — rings.
3. **Your contacts** — rings (matched on-device only).
4. **Known spam list** — rejected. The list is *downloaded* to your phone
   and matched *locally*; your incoming numbers are never sent to a server.
5. **Blocked prefixes / area codes** you choose — rejected.
6. **Private / hidden numbers** — your rule (reject or allow).
7. **Everyone else (unknown)** — silenced by default, or rejected, your
   choice. Silenced calls still land in the log, so a legitimate caller you
   don't know yet is one tap from your allowlist.

## The spam list

Two public sources, merged and de-duplicated on-device (about 92,000
numbers):

- [MalwareWorld suspicious phones](https://malwareworld.com) — an
  open-source aggregate of 500+ blacklists, regenerated daily.
- [FCC unwanted-call reports](https://opendata.fcc.gov) — numbers reported
  to the FCC at least twice in the last 90 days.

Updates are automatic once a day in the background (survives reboot), or
tap **Update spam list now** and watch the result line confirm what
happened, with per-source counts and timestamps. A failed or suspiciously
small download never replaces a good list.

## Privacy

- Incoming numbers are matched on your phone. Nothing about your calls
  leaves the device.
- The only network traffic is downloading the two public spam lists.
- Permissions: **READ_CONTACTS** (so contacts always ring),
  **POST_NOTIFICATIONS**, **INTERNET** (list downloads only), and
  **RECEIVE_BOOT_COMPLETED** (so the daily update survives a restart).
- No account, no ads, no tracking, no analytics.

## Requirements

- Android 12 (API 31) or newer.
- You approve one system dialog to grant the call-screening role. The app
  does not replace your dialer and needs no root.

## Building

Framework-only Java — no Gradle, no AndroidX, no third-party dependencies.
`manual-build/build.sh` builds and signs with your own keystore supplied
through environment variables (`ANDROID_SDK`, `KS_FILE`, `KS_PASS`,
`KS_ALIAS`).

## License

Apache License 2.0 — see [LICENSE](LICENSE).
