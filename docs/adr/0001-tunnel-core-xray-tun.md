# ADR 0001 — Official Xray core with native Android TUN

- **Status:** Accepted; minimal-client cutover 2026-11-17.

## Decision

Bundle the **unmodified official [XTLS/Xray-core](https://github.com/XTLS/Xray-core)**, release `v26.11.9`, commit [`676eaf66f8f05d4d558ee7a74b4736623d3feeb9`](https://github.com/XTLS/Xray-core/commit/676eaf66f8f05d4d558ee7a74b4736623d3feeb9). No patterniha or other fork is used.

- JNI wrapper: [2dust/AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite), `v26.11.9`, commit [`b5a377087e74eaa34e86718710b04c50f4b767f5`](https://github.com/2dust/AndroidLibXrayLite/commit/b5a377087e74eaa34e86718710b04c50f4b767f5). Wrapper Go source is unchanged; its module replacement points to the official checkout.
- Artifact: `app/libs/libv2ray.aar`; SHA-256 **`4c057093d5daf39e06c38cf8864e9279328a45cecd1296371d914522935aa63e`**.
- Native targets: Android ARMv7 and ARM64, API 24; Go 1.27.4, NDK `28.2.13676358`, `golang.org/x/mobile` `v0.0.0-20261011034528-197770444867`.
- The core's Android `tun` inbound duplicates the application's TUN descriptor. Stop the native core before closing the application's descriptor.
- Native startup and teardown run on IO workers. The JNI wrapper writes the TUN descriptor to process-wide state, so tunnel and probe controllers share a single native lease. Kotlin waits for native startup and authenticated listener readiness, and retains the TUN descriptor until the native stop is acknowledged. Monotonic attempt IDs prevent delayed cleanup from stopping a newer connection.
- There is no tun2socks process or simulated/direct fallback runtime.

## Minimal runtime contract

`ClientPolicy` independently gates imports, stored-profile selection and compilation. Allowed protocols are VLESS, VMess, Trojan, authenticated-encryption Shadowsocks and SOCKS; supported stream transports are TCP, WebSocket, gRPC, HTTPUpgrade and XHTTP (`auto`, `packet-up`, `stream-up`, `stream-one`). TLS certificate verification cannot be disabled. VLESS without payload encryption requires TLS or TCP REALITY; `xtls-rprx-vision` and `xtls-rprx-vision-udp443` are accepted on TCP VLESS. Official `mlkem768x25519plus` VLESS encryption (native/xorpub/random, 0rtt/1rtt) is accepted independently of stream TLS, with case-sensitive public keys preserved through compilation. This is a core protocol option, not a user experimental opt-in. HY2, WireGuard/AWG, MASQUE, ECH, final masks and other optional experimental enhancements are rejected, never silently downgraded. Ordinary SOCKS retains the imported cleartext proxy semantics; TLS is used only when configured.

Every settings boundary in the tunnel manager and compiler projects persisted settings through the fixed minimal baseline. Previous experimental opt-ins, relays, custom rules, split tunneling and adaptive stages cannot reactivate capabilities. Unsupported profiles are ineligible. Room v11 distinguishes unreported quota fields from zero and records pending settings in the same transaction as a library restore. Older pre-release schemas have no migration and are not erased automatically.

IPv4/IPv6 device traffic enters Xray's TUN. Fixed app-owned rules send local/private ranges and an automatically inferred device country DIRECT, block the bundled advertising category and non-forwardable reserved destinations, and proxy unmatched traffic. Geographic time-zone metadata takes precedence over conflicting locale; explicit locale country is the fallback, never language alone. Shared/unknown hints without a country do not create a regional bypass. Common domestic suffixes (and explicit Iranian services) are direct; globally marketed ccTLDs are excluded. Iranian devices resolve IPv4-only because IPv6 transit has been repeatedly withdrawn inside Iran, so AAAA answers would only add failed attempts. DIRECT traffic is not VPN-protected. Imported/stored routing rules do not override this policy.

Ordinary TUN DNS traffic is intercepted before IP routing. Local/dotless address queries stay strictly on the system resolver (`finalQuery`); domestic address queries prefer the system resolver; public address queries use cached DoH through the proxy, with literal-IP endpoints to avoid direct bootstrap lookups. Both IP families remain enabled outside Iran (Iran is IPv4-only, see above), stale cache reuse is limited to 60 seconds, and resolver fallback is sequential. Non-address DNS records are forwarded over TCP through the proxy (with local domains returning NXDOMAIN locally); advertising queries receive NXDOMAIN, and opportunistic Private DNS probes to `10.89.0.2:853` are dropped. Routing-only HTTP/TLS sniffing does not replace destinations, so `AsIs` routing matches `geoip:` rules directly on TUN destination IPs without redundant routing-time DoH lookups. QUIC and BitTorrent are not blanket-blocked.

The app UID is excluded from the VPN to prevent core dial-out loops. Each attempt creates a loopback-only SOCKS listener with fresh credentials and routing pinned to the proxy ahead of DIRECT rules. The connection deadline is 25 seconds for up to five ranked candidates, using cancellable HTTPS data-path checks. A failed candidate is retired before starting another. Authenticated proxy connectivity, proxied DNS, and Android VPN route posture are separate observations. Accepted `VERIFIED`, `PARTIAL`, or `INCONCLUSIVE` connectivity resets the recovery budget. Physical-network handoff rechecks the live attempt.

Subscription requests use the current attempt's verified SOCKS path when available; otherwise they use protected direct sockets. A request using an attempt ends if that attempt retires. HTTPS is required except for loopback HTTP; up to five validated redirects share one call deadline. Scheduled refreshes require a validated physical network, use bounded backoff, and coalesce with an overlapping manual refresh of the same subscription.

Home centers on Connect, Location, and Subscriptions. The duration ticker runs only while Home is resumed. Connection Details labels `proxy-out` counters **Proxied traffic**. Native counter samples are attempt-scoped, suppressed in the background, and discarded across handoffs. Native shutdown and network changes are callback-driven. Always-On waits for a restore in progress, retries pending settings and locale reconciliation, and fails clearly if settings cannot be read.

The wrapper's unused full geodata assets remain omitted from the AAR. The app instead bundles country-only GeoIP (all 249 ISO countries plus PRIVATE, IPv4/IPv6) and ads-only GeoSite snapshots. `CoreRoutingAssets` verifies packaged hashes and repairs installed files atomically before supplying their location to the native core. The derived Kotlin GeoIP index is loaded or repaired off the main thread at first use. There is no first-run network dependency or background database updater. The country data is approximately 4.6 MB compressed / 23.9 MB extracted; Xray loads only requested rule entries. `tools/geodata/generate.py` reproduces the pinned assets and records source checksums, licenses and lossless coverage verification. Full official native core code is retained.

## Rebuild

With Go 1.27.4, a JDK on `PATH`, and `ANDROID_HOME` / `ANDROID_NDK_HOME` set:

```sh
git clone https://github.com/XTLS/Xray-core.git
git -C Xray-core checkout 676eaf66f8f05d4d558ee7a74b4736623d3feeb9
git clone https://github.com/2dust/AndroidLibXrayLite.git
git -C AndroidLibXrayLite checkout b5a377087e74eaa34e86718710b04c50f4b767f5
cd AndroidLibXrayLite
go mod edit -replace=github.com/xtls/xray-core=../Xray-core
mv assets ../unused-geodata
go install golang.org/x/mobile/cmd/gomobile@v0.0.0-20261011034528-197770444867
go install golang.org/x/mobile/cmd/gobind@v0.0.0-20261011034528-197770444867
gomobile init
GOFLAGS=-p=2 gomobile bind -v -target=android/arm,android/arm64 -androidapi 24 \
  -trimpath -ldflags='-s -w -buildid= -checklinkname=0' \
  -o /path/to/project/app/libs/libv2ray.aar ./
```

The recorded checksum identifies the artifact built for this cutover, not a guarantee that ZIP/JDK metadata from every build environment is byte-identical. Kotlin tests and Android packaging are verified separately by the release build; this ADR does not claim a device/server tunnel smoke test.

## Licensing and source availability

- Official Xray core: MPL-2.0; license text in `docs/licenses/XRAY-CORE-MPL-2.0.txt`.
- AndroidLibXrayLite: LGPL-3.0; license text in `docs/licenses/ANDROIDLIBXRAYLITE-LGPL-3.0.txt`, with the incorporated GPL-3.0 text in `docs/licenses/GPL-3.0.txt`.
- Go runtime: BSD-style license in `docs/licenses/GO-BSD.txt`. The pinned upstream module graphs retain their dependency license notices.
- Native code is shipped in replaceable JNI shared libraries inside the AAR; the wrapper and core are linked together within those libraries. The public pinned sources and rebuild instructions above identify the exact corresponding sources and changes (module replacement and omission of unused assets). Preserve upstream notices and provide the materials and replacement/relinking rights required by the LGPL when redistributing. Rebuilding and signing a replacement APK does not require the distributor's private signing key.
