# LuxyNet Android

A minimal native Android Xray client: **import your configuration, then connect**.

> **Builds & releases:** hosted GitHub Actions is intentionally disabled (account Actions
> billing failure since 2026-11-20). The authoritative release gate is the local
> `scripts/release-gate.sh` — see `docs/release-process.md`.

## 4.0.1

- **Subscription security:** HTTPS subscription URLs cannot reach private or reserved IPs. Direct and SOCKS-proxied fetches validate literal IPs, all DNS answers, and every redirect target. Canonical loopback (`localhost`, `127.0.0.0/8`, and `::1`) remains supported over HTTP and HTTPS.

## 4.0.0

- **Stability:** Connection attempts own their native core, tunnel verification, and teardown. Handoffs discard stale results; subscription refreshes coalesce and back off, and restore settings reconcile before connecting.

- **Exact Server:** Choose one configuration from Location or a server’s details. Recovery stays on that server; if it is unavailable, choose another server, a country, or Automatic. The exact choice stays on this device and clears on restore.
- **Offline QR import:** Scan a code with the camera or pick a saved image from **Add configuration**. Decoding works offline. A subscription QR shows the provider host, optional name, and refresh schedule for approval before any fetch.
- **Traffic Rules and per-app split tunneling:** Choose **Automatic** (device-region rules), **Iran Direct** (bundled Iranian IP ranges and domestic domains), or **Proxy Everything**. **Bypass LAN** and **Block ads** start enabled. Android applies your per-app exclusions, which stay local to the device. Saved changes apply on the next connection or when you tap **Reconnect**.
- **Quick Settings Tile:** Add **LuxyNet VPN** in Android’s Quick Settings editor. Tap to disconnect or cancel a connection. With VPN permission and an eligible selected target, an idle tap connects; when action is needed in the app, the tile opens Home. The tile shows only connection status.
- **Network Diagnostics:** Open **Tools** on Home or use **Connection Details**. **Direct Path** tests HTTPS 204 over one validated physical network, outside the VPN. **VPN Tunnel** uses the verified tunnel for HTTPS latency, exit lookup, and a download sample of up to 1 MiB and eight seconds. Changing routes cancels the test. The sample includes request time and is not a sustained speed test.
- **Log Console:** From the same tools, filter recent events by category, copy the visible redacted log, or clear it. The console keeps the latest 250 entries of the current app session; Room keeps at most 300 recent redacted events.
- **Storage:** Room v12 and encrypted backup v2. Backups preserve the routing mode and LAN/ad settings. Incompatible databases are left in place, and older backup versions are rejected.

**Coming from v3.8.3:** A clean install is required. Before uninstalling, save your original configuration links and subscription URLs for reimport, and keep an encrypted backup for use with the old app. Version 4.0.0 cannot import a v3.8.3 (v1) backup.

## 3.8.3 — Hardening and background subscription refresh

- Request the runtime `POST_NOTIFICATIONS` permission before connecting on Android 13+; the status notification is no longer silently dropped after a VPN-permission grant. Always-on starts of an idle tunnel now show *Connecting* instead of a stale *Disconnected* state.
- Subscription refreshes reject public cleartext `http://` URLs at import, edit and fetch time (localized message; loopback panels keep working) — server addresses and UUIDs are no longer exposed to the network in plaintext.
- `autoUpdateHours` background refresh is wired up: per-subscription refresh alarms (inexact `setAndAllowWhileIdle`, no extra permission) fire through `SubscriptionRefreshReceiver`, re-arm after boot via `SubscriptionBootReceiver`, and are rescheduled on app start, after subscription changes and after backup restore. `autoUpdateHours <= 0` disables a subscription's auto-refresh.
- Core shutdown no longer blocks connects: `XrayEngine.stop()` snapshots the controller and runs `stopLoop()` on a dedicated daemon executor, so a stalled teardown cannot hold off a newer connection attempt. Blocking native speed measurements (`measureOutboundDelay`) run on a bounded 2-thread daemon pool instead of `Dispatchers.IO`.

## 3.8.2 — Persian units, backup separation, and source messaging

- Display traffic and quota as decimal KB/MB/GB (کیلوبایت، مگابایت، گیگابایت), converting from bytes by 1,000. Binary quantities are not relabeled.
- Persian digits follow the Persian locale. Dates stay Gregorian; only the digits change.
- Add Configuration contains import actions only. Backup & Restore is a separate sheet. Export stays available while connected; restore still requires a disconnect.
- When every source is disabled, Home offers Enable a source and does not connect by itself. The next-connection note appears only after a source change while a tunnel is active.

## 3.8.1 — Connection verification and cleanup safety

- Keep a tunnel connected when exit-country verification is inconclusive, and reject only a verified exit in a different country. Automatic connect uses stored health order instead of a TCP pre-check. Repeated timeouts are not suggested for Trash. A connection error appears once, and same-name cards show a short non-secret identity.

## 3.8.0 — Home and source management refresh

- Show elapsed time on the Home connection orb. Expanded connection details show the exit IP, country flag when known, and cumulative transfer totals.
- Use compact subscription cards with next-connection switches and expandable usage, expiry, refresh, and editing controls.
- Filter manual configurations by health, preference, and country verification, and select matching configurations for bulk actions.
- Explain Smart Cleanup suggestions with labeled evidence, remember configurations marked Keep, and preserve Trash restore and permanent-delete confirmation.
- Balance the Home power control in the viewport so Connection Details can expand without shifting it, and keep the source count secondary.
- Hide the Manual Configurations connection switch when that source is empty, and offer the existing import sheet instead.
- Show a country configuration count only when more than one eligible configuration matches, and size Smart Cleanup to its content with the owning source named in Preview.

## 3.7.1 — Security, DNS, Trash retention, and UI audit fixes

- Restore built-in Xray DNS policy (`BuiltInNetworkDefaults.dns`) in compiled tunnel configs, keep TUN fail-closed during recovery, and replace hardcoded leak-check posture flags with live `ConnectivityManager` `LinkProperties` inspection (`VpnPostureInspector`), gating `"Protected"` strictly on verified exit + active system lockdown.
- Harden `TunnelManager` and `NetworkMonitor` startup offline detection, flap-resistant recovery budgets, `EXIT_COUNTRY_MISMATCH` classification, `onAlwaysOnStart` / `onServiceDestroyed` / `onDestroy` lifecycle races, and `ConfigFingerprint`-keyed exit verification caching.
- Fix 30-day `Trash` retention (`expiresAt` index + Room DB v7→v8 migration, hourly purge, removal of 10-batch cap, duplicate/orphan restore handling, subscription-refresh suppression), unify Trash under `SmartCleanupSheet` with keyed `LazyColumn`, `Select all`/`Clear`, and full-name detail inspection.
- Fix Home orb vertical stability (`BoxWithConstraints`), `DetailValueRow` label wrapping, disconnected/reconnecting Connection Details gating, `homeTelemetry` lint compliance, accurate eligible/country/source counts, `SubscriptionsPage` badge/quota layout, 7-day exit verification expiry, and `NO_INTERNET` health preservation.

## 3.7.0 — Tunnel reliability, connection details, smart cleanup, preferred servers, and encrypted backup

- Add expandable `Connection Details` card on Home with live session duration, download/upload throughput and totals, verified exit IP/country, DNS/IPv6/Always-on/Lockdown posture badges, and on-demand `Verify exit` and `Leak check` actions (`TunnelLeakChecker`, `ExitCountryVerifier`).
- Add smart reconnect and network-transition handling (`NetworkMonitor`, `TunnelManager`) with bounded exponential backoff, automatic failover across healthy candidates, and honest `Reconnecting` / `Failover` / `Protected` / `Unverified` status reporting.
- Add structured error classification (`ErrorClassifier`) and sensitive-data redaction (`SensitiveDataRedactor`) for user-facing error banners and technical details.
- Add `Smart Cleanup` analyzer and sheet (`SmartCleanupAnalyzer`, `SmartCleanupSheet`), 30-day `Trash` soft-delete retention with restore/permanent delete, and preferred/pinned server prioritization (`Preferred` filter and star toggle) with Room DB v6→v7 migration.
- Add versioned AES-256-GCM encrypted backup export and restore (`LuxyBackupManager`, `BackupRepositoryHelper`, `BackupRestoreDialogs`) covering manual profiles, subscriptions, subscription node preferences, and app settings.

## 3.6.0 — Connection sources, manual configuration management, health tracking, and layered country detection

- Add per-source connection toggles (`Connection Sources` sheet on Home and switches on Subscriptions) so Automatic connects only through enabled subscriptions and/or manual configurations, with pending-reconnect notice when changed while connected.
- Add `Manual Configurations` management overlay with search, health/status filters (`All`, `Working`, `Failed`, `Untested`, `Disabled`, `Invalid`, `Unclassified`), per-config and bulk enable/disable, protocol-aware retesting (`XrayServerProbe`), canonical SHA-256 deduplication (`ConfigFingerprint`), soft-delete backups with Undo/Restore, and legacy ownership reclassification.
- Add health-aware candidate ranking (`AutomaticServerSelector`, `ConfigurationHealthTracker`) with network-fingerprint invalidation and exponential failure cooldowns without deleting failed configs.
- Add layered country detection (`CountryDetector`, offline `GeoIpDatabase` backed by `geoip.dat`, CDN/Anycast filtering, and Stage 3 proxy-only `ExitCountryVerifier`) plus manual country assignment and Room DB v5→v6 migration.

## 3.5.0 — UI redesign and Add Configuration flow

- Redesign Home and Subscriptions with a dark-and-gold visual theme (`#0B0B0D` background, `#161618` cards, `#E2B46B` accent), static dotted globe backdrop, and streamlined Home controls (`LuxyNet` / `Subscriptions` header, power orb, country selector pill, and server count footer).
- Redesign Subscriptions with a compact `+` action button, accurate status pills (`Active` only when servers exist and the latest update succeeded without expiry or quota exhaustion), two-column usage/expiry grid hiding `Time remaining` when expiry is absent, and `Refresh` / `Edit` / `Delete` card actions.
- Add the `Add Configuration` bottom sheet (`Import from clipboard`, `Import from file`, `Add subscription URL`) and inline `Add subscription URL` form with HTTP(S) validation and duplicate-URL deduplication.

## 3.4.0 — Country selection

- Add a location selector pill on Home (`Automatic` by default) and a bottom sheet listing countries derived from imported server remarks (flags, English/Persian country names, safe ISO codes, and city aliases) without inventing locations from hostnames or IPs.
- Persist the selected country across restarts, filter connection candidates to the chosen country, and show a clear unavailable-country notice without silently switching locations when no matching servers exist.
- Confirm before switching locations while connected or connecting, disconnecting and reconnecting cleanly or reporting connection errors honestly.

## 3.3.2 — DNS, routing, failover, and protocol fixes

- Forward non-address DNS records (`HTTPS`/`SVCB`/`TXT`/`SRV`/`MX`/`PTR`) over proxied TCP DNS while returning NXDOMAIN locally for `.local`/`.lan`/`.home.arpa`/`localhost`.
- Prevent local/dotless DNS queries from falling back to public DoH when the system resolver fails, and drop opportunistic Private DNS probes to `10.89.0.2:853`.
- Switch routing `domainStrategy` to `AsIs` (TUN `routeOnly` already preserves destination IPs for `geoip:` rules) and set a 64 KiB per-connection pipe buffer with stats disabled.
- Race verification endpoints concurrently, reuse the TUN descriptor across candidate retries, fix early-cancel foreground service cleanup, prune stale routing asset directories, and pre-warm asset extraction on startup.
- Accept `xtls-rprx-vision-udp443`, `packetEncoding=xudp` in VLESS URIs, and all official XHTTP modes (`auto`, `packet-up`, `stream-up`, `stream-one`).

## 3.3.1 — Iran-specific DNS and direct routing

- Iranian devices resolve IPv4-only because IPv6 transit is repeatedly withdrawn there; other regions stay dual-stack.
- Zarinpal, Varzesh3, Okala, Basalam and Jabama now route DIRECT.

## 3.3.0 — Built-in network defaults

- No new controls or setup. A geographic device time zone determines the DIRECT country; an explicit device locale country is the fallback for unknown/shared zones. Language alone is not location. Ambiguous cases keep public traffic proxied; device settings are hints, not physical geolocation.
- Private/local IPv4 and IPv6 ranges and the inferred country's IP ranges go DIRECT. Country-domain suffixes also go DIRECT, except globally marketed/undelegated suffixes. Iran includes the supplied domestic-service domains. Iranian devices receive IPv4-only DNS answers because Iranian IPv6 transit is intermittently withdrawn. DIRECT traffic is outside VPN protection.
- Intercept ordinary TCP/UDP DNS from the TUN. Local/domestic address lookups use Android's system resolver; other address lookups use cached, tunneled Cloudflare DoH with Google DoH fallback and a 60-second stale allowance. Outside Iran, answers are dual-stack. No parallel duplicate resolver queries. Other DNS record types remain available over proxied TCP DNS.
- Block the packaged advertising-domain category, returning DNS NXDOMAIN, plus unspecified/multicast/reserved destinations unsuitable for Internet forwarding. No blanket QUIC/UDP-443 or BitTorrent block. HTTP/TLS sniffing is routing-only, without destination rewriting.
- Tunnel verification always uses the proxy, even when a DIRECT rule would otherwise match. Unmatched traffic defaults to the selected proxy. Old user routing rules and experimental preferences remain inactive.
- Country-only IPv4/IPv6 geodata and a small ads-only domain set are bundled, versioned and extracted once; no recurring downloads or policy polling. The country database adds about 4.6 MB compressed / 23.9 MB installed. Sources, licenses, checksums and the reproducible generator are in `tools/geodata/` and packaged asset notices. Data is a pinned snapshot, updated with the app—not a real-time threat feed.

## 3.2.0 — Subscription management

- Home keeps clipboard/file import and automatic connection. Its Subscriptions link opens a separate management page; Android Back returns Home.
- View saved subscriptions, server counts, provider-reported used/remaining/total traffic, expiry, remaining time and last successful refresh. Missing quota or expiry is shown as not reported, never invented.
- Edit names and HTTP(S) links, refresh on demand, or confirm deletion of a subscription and its servers. Mutations require disconnection; browsing does not interrupt the VPN. Failed refreshes preserve working servers and show their cached status.

## 3.1.1 — Encrypted VLESS import correction

- Recognize official Xray VLESS `mlkem768x25519plus` encryption, including subscriptions with `security=none`. Stream TLS and VLESS payload encryption are separate layers.
- Preserve the imported encryption string and public-key case through JSON/URI import and native configuration compilation. No experimental setting is required; unencrypted VLESS without TLS/REALITY remains rejected.

## 3.1.0 — Minimal client

- One screen with clipboard import, an optional configuration-file picker, and connect/cancel/disconnect. No server editor, manual ping requirement, tools, statistics, subscription dashboard, themes, or experimental switches.
- Import HTTP(S) subscriptions, Base64 link lists, stable proxy links, and Xray JSON objects/arrays. Subscription imports finish fetching and saving before connection becomes available. Failed refreshes preserve working profiles; input is bounded to 8 MiB.
- Connect automatically: compare TCP response times with four workers and a four-second overall selection window. Completed responses rank first; unmeasured servers remain fallbacks. A single server skips comparison.
- Verify an actual HTTPS response through the local Xray SOCKS inbound before reporting connected. Try up to three ranked candidates within a 25-second connection deadline. TCP latency alone is not proof of authentication, throughput, or the globally fastest server.
- No continuous animations, traffic-statistics sampling, recurring network probes, or background diagnostic scans. This removes unnecessary application work; battery/RAM/performance claims still require device measurements.
- Persian and English resources, localized displayed digits, readable RTL layouts, system-bar insets, and large-font scrolling.

Android requires VPN permission on first connection. Importing a copied subscription and tapping Connect otherwise needs two actions.

## Supported configuration

The bundled core is **official XTLS/Xray-core v26.11.9**, not a fork. See [core provenance, exact pins, licenses and rebuild instructions](docs/adr/0001-tunnel-core-xray-tun.md).

The minimal client accepts VLESS with TLS, TCP REALITY or official ML-KEM payload encryption, VMess, authenticated-encryption Shadowsocks, Trojan TLS, and SOCKS. Supported stream transports: TCP, WebSocket, gRPC, HTTPUpgrade and XHTTP. Ordinary SOCKS is not encrypted unless its imported configuration specifies TLS.

Only representable Xray outbounds are imported. Android owns the TUN, local listeners, DNS and built-in routing; imported app-managed directives are not executed and are reported. Unsupported outbound options are rejected rather than silently approximated. Clash/sing-box configurations, HY2, WireGuard/AWG, MASQUE, ECH and other optional experimental extensions are unavailable. Previous opt-ins cannot re-enable them. Existing unsupported stored profiles are preserved but cannot connect.

## Build and verify

Requires JDK 17 and Android SDK 36:

```sh
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleRelease
```

APK output: `app/build/outputs/apk/release/` (ARM64, ARMv7 and universal variants).

Set `LUXY_SCREENSHOTS_DIR` when running `MinimalHomeTest` and `MinimalActivitySmokeTest` to capture native Robolectric renders, including the real clipboard-to-Room import path. These checks do not replace physical-device VPN authentication, cancellation/revocation, network-handoff or battery testing.
