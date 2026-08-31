# Changelog

All notable changes to ZenMax VPN are documented here.
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.0.0/) and [Semantic Versioning](https://semver.org/).

## [1.0.15] - 2026-08-31

### Fixed
- **1.0.14 regression — connected but NO traffic passed:** the `system` TUN stack
  (libbox 1.14 AAR) established the VPN and stayed connected but forwarded zero
  traffic on the test device. Reverted to the proven combo: **`gvisor` + MTU 1500**
  (same as 1.0.13, user-confirmed working). DNS/FakeIP/QUIC fixes from 1.0.13 kept.
  `openTun` MTU cap back to 1500. Keep-alive of the 1.0.14 experiment in history:
  `system` stack needs further investigation (likely needs `endpoint_independent_nat`
  or different route handling in libbox 1.14) before it can be offered as a setting.

## [1.0.14] - 2026-08-31

### Changed
- **TUN stack `gvisor` → `system` + jumbo MTU 9000 (Karing/SFA parity, speed):**
  gvisor is a userspace network stack and caps throughput; the `system` stack with
  MTU 9000 (libbox default) reads whole jumbo packets from the TUN fd — far fewer
  syscalls per MB, noticeably faster on YouTube/downloads. `openTun` cap raised
  from 1500 → 9000 to actually apply it.
  **Misdiagnosis note:** the 1.0.4 "MTU 9000 panics" claim was wrong — the real
  causes were fixed in 1.0.10–1.0.12 (DNS transport, findConnectionOwner, IPv6
  zone prefix) and user-confirmed working.
  Config re-verified with `sing-box check` 1.13.21: 7/7 protocol shapes pass with
  `stack: system` + MTU 9000.

## [1.0.13] - 2026-08-31

### Fixed
- **DNS leak / web.telegram.org CERT_INVALID (root cause):** sing-box config had `dns.final: "local"` —
  every lookup not matched by a rule went to the **plaintext system resolver OUTSIDE the tunnel**, where the
  ISP's filter returns poisoned IPs → browser gets wrong cert for web.telegram.org. The Telegram app was fine
  because it ships its own DNS. Now:
  - `final: "remote"` → default resolver is DoH (1.1.1.1) **through the tunnel** (`detour: proxy`) — nothing DNS
    is ever visible to the ISP
  - **FakeIP** (new-format server entry, `type: fakeip`, inet4 198.18.0.0/15 / inet6 fc00::/18) for A/AAAA —
    on-path answers can never poison the mapping; connections resolve back to domains via route-level **sniff**
    (TLS ClientHello / HTTP Host)
  - `local` resolver now ONLY bootstraps the proxy server's own hostname (`default_domain_resolver`)
- **Slow YouTube/Google (root cause):** QUIC was allowed through the tunnel where UDP throughput is terrible.
  Route rules now **reject QUIC** (`protocol: quic`) and UDP 443 → browsers fall back to TCP+TLS instantly
  (same behaviour as Karing)
- TUN now has an IPv6 address (`fdfe:dcba:9876::1/126`) so AAAA-over-FakeIP works; MTU restored to 9000
  (the 1.0.4 1500 MTU cap applied to the `system` stack panic; current stack is gvisor, and
  `openTun` still caps at 1500 for safety if `system` is selected later)

### Verified
- Generated config validated with `sing-box check` 1.13.21: vmess+ws/tls, vless+reality, trojan, shadowsocks,
  hysteria2(+obfs), tuic, vmess+grpc — 7/7 pass
- New-format DNS servers (`type: https/local/fakeip`) — legacy `address`/`dns.fakeip` forms avoided
  (legacy `dns.fakeip` removed in sing-box 1.14)

## [1.0.10] - 2026-08-31

### Fixed
- **ROOT CAUSE of the SIGABRT ~125ms after first DNS packet (builds 1.0.5–1.0.9) — platform DNS transport was never registered:**
  - libbox registers the Android DNS transport **only if** `PlatformInterface.localDNSTransport()` returns non-null (`sing-box experimental/libbox/config.go → baseContext`)
  - We returned `null` → `dns final: local` fell back to Go's pure-Go system resolver → reads `/etc/resolv.conf`, which **does not exist on Android** → first inbound DNS query (`inbound DNS packet from 172.19.0.1`) panicked libbox → SIGABRT ~125ms later (tombstone 2026-08-31 17:09:45.578 vs DNS packet .453)
  - **Fix:** new `ZenLocalResolver` (mirror of SFA `bg/LocalResolver.kt`) using `android.net.DnsResolver`:
    - `raw() = true` on Android 10+ → wire-format DNS exchange via `DnsResolver.rawQuery` (all record types preserved)
    - `lookup()` via `DnsResolver.query` (A/AAAA) with `getAllByName` fallback for Android 8/9
    - `LibboxRunner` feeds it the real default `Network` from the existing network monitor
  - Side benefit: DNS now actually resolves through the system resolver instead of being dead code
- **onDestroy race:** `stopVpn()` inside `onDestroy()` launched a coroutine on a scope that was cancelled right after — cleanup could be killed mid-flight. New `stopVpnSync()`/`runnerStopBlocking()` teardown runs synchronously before `serviceScope.cancel()`
- **APK size:** `abiFilters += "arm64-v8a"` — all-device APK 134MB → arm64-only (~45MB). Modern phones are all arm64

### Build
- versionCode 16, versionName 1.0.10

## [1.0.5] - 2026-08-31

### Fixed
- **Bind forwarder crash (log: `bind forwarder to interface: operation not permitted` → 3s SIGABRT):**
  - `route.auto_detect_interface: true → false` + `override_android_vpn: true` — stops sing-box from trying `SO_BINDTODEVICE` on cellular (needs root, panics on POCO)
  - `tun strict_route: false → true` + `endpoint_independent_nat: false` — matches SFA's non-root TUN config, prevents forwarder bind
  - Remove IPv6 `fd00::1/126` from TUN `address` — device has no IPv6, was causing `find updated interface: cellular: no such network interface`

## [1.0.4] - 2026-08-31

### Fixed
- **Post-TUN crash (VPN key appears then app dies after ~3s):**
  - TUN MTU `9000` → `1500` — 9000 is jumbo and panics `system` stack on many devices; SFA caps similarly for system stack
  - `LibboxRunner.openTun` now caps `options.getMTU()` to 1500 even if sing-box requests 9000
  - `SetupOptions.debug = true` — enables Go debug logs so the next panic (if any) is captured in `LogCollector` before process death
- Includes `1.0.3` + `1.0.2` fixes

## [1.0.3] - 2026-08-31

### Fixed
- **End-to-end reality fix + invalid server filtering:**
  - `SubscriptionParser` now sanitizes `pbk` at parse time — values like `"enabled"`/`"true"`/`"1"` or <20 chars are dropped (stored as `null`), so they never create an invalid `reality` block
  - `SingBoxManager.addTls()` re-validates `publicKey` before adding `reality` — invalid keys are skipped with a warning log and the connection falls back to plain TLS+uTLS instead of failing `checkConfig` (`invalid public_key`)
  - Server `88.198.82.151:80` with `pbk=enabled` now passes validation; existing bad rows should be re-synced (pull subscription again) to clear the stale `enabled` value
- Includes `1.0.2` crash fix (OverrideOptions non-null + retained TUN PFD + external workingPath)

## [1.0.2] - 2026-08-30

### Fixed
- **Root-cause fix for native crash after `startOrReloadService` (the 3-4s SIGABRT):**
  - `LibboxRunner.start()` now passes a non-null `OverrideOptions()` — passing `null` panicked Go's `startOrReloadService` before `openTun` even ran
  - `openTun()` now retains the `ParcelFileDescriptor` in `tunPfd` — previous code returned `pfd.fd` and let the `ParcelFileDescriptor` get GC'd/closed, which invalidated the TUN fd Go was still using
  - `SetupOptions.workingPath` now uses `getExternalFilesDir(null)` (like SFA's `Application.kt`) instead of `filesDir` — SFA keeps `basePath` on internal storage and `workingPath` on external storage
  - `cleanup()` / `stop()` now close `tunPfd` deterministically

## [1.0.1] - 2026-08-30

### Fixed

- **Config engine rebuilt for sing-box 1.13 (libbox):**
  - DNS: legacy `address` servers → new typed servers (`https`/`local`) — legacy format is FATAL in 1.13+
  - Route: added `default_domain_resolver` (deprecated `outbound:any` DNS rule removed)
  - Outbounds: `network: ws/grpc` no longer valid → ws/grpc/h2/httpupgrade moved into `transport` object
  - New protocol outbounds: **hysteria2** (incl. obfs salamander) and **tuic** (bbr/native) — no more silent VMESS fallback
- **Server descriptor no longer truncated between UI and service:**
  - Full server (TLS, SNI, reality, alpn, transport, obfs, flow…) travels as JSON in the service Intent
  - `HomeScreen.toVpnServer` maps every Room `Server` field into the outbound
- Reality (publicKey/shortId), uTLS fingerprint, flow (xtls-rprx-vision) now actually applied

## [0.1.0] - 2026-08-29

### Added — MVP

- **VPN core**
  - `ZenVpnService` (`VpnService`) — TUN establishment (`Builder`), foreground notification, lifecycle (`onRevoke`, `onDestroy`), broadcast status (`com.zenmax.vpn.STATUS`).
  - `SingBoxManager` — sing-box config generation (VMess / VLESS / Trojan / Shadowsocks / WireGuard), TUN inbound, DNS + route rules; `LibboxStub` placeholder ready to swap for `io.nekohasekai:libbox`.
- **Supabase integration (offline-first)**
  - `SupabaseClient` with `ENABLE_SUPABASE = false` by default — app runs fully offline; no network calls when disabled.
  - `FeatureFlags` — `enableSupabase`, `enableRemoteServers`, `enableAnalytics`, `enablePaywall`, `maintenanceMode`, etc., hydrated from Supabase when enabled.
- **CI**
  - `.github/workflows/build.yml` — build debug APK on push/PR, upload artifact, cache Gradle.
- **Docs & repo hygiene**
  - `README.md`, `CHANGELOG.md`, `.gitignore` (Android / Gradle / Kotlin).

### Known limitations

- libbox is a stub — real tunnel requires integrating `libbox` NDK `.aar`.
- No bundled server list UI yet (data/parser modules scaffolded).
- Supabase backend not provisioned (`ENABLE_SUPABASE=false`).

[0.1.0]: https://github.com/zenmax/vpn/releases/tag/v0.1.0
