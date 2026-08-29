# Changelog

All notable changes to ZenMax VPN are documented here.
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.0.0/) and [Semantic Versioning](https://semver.org/).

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
