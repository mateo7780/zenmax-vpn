# ZenMax VPN

> Minimal, offline-first Android VPN client — sing-box (libbox) + optional Supabase backend.

![Build](https://github.com/zenmax/vpn/actions/workflows/build.yml/badge.svg)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9-blue.svg)](https://kotlinlang.org)
[![Min SDK](https://img.shields.io/badge/minSdk-26-green.svg)](https://developer.android.com)

## مستندات پروژه (فارسی)

مرجع کامل و همیشه‌به‌روز در پوشهٔ [`docs/`](docs/README-FA.md):
معماری اپ و ورکر · سیاست‌های کلادفلیر (قواعد سخت ضد بن) · عملیات/انتشار/دیپلوی/دیباگ · تاریخچهٔ فازها و درس‌ها.

## Features (MVP 0.1.0)

- **System VPN** via `VpnService` + TUN — full-tunnel, foreground service, survives permission revoke.
- **sing-box engine** — config generation for VMess / VLESS / Trojan / Shadowsocks / WireGuard. Currently ships with a `LibboxStub`; drop in the real `libbox` AAR with zero API changes.
- **Offline-first** — works with no backend. Supabase is gated behind `ENABLE_SUPABASE=false` (see `SupabaseClient.kt` / `FeatureFlags.kt`).
- **CI** — GitHub Actions builds debug APK on every push and uploads the artifact.

## Project structure

```
app/src/main/java/com/zenmax/vpn/
  service/
    ZenVpnService.kt     # VpnService, TUN, foreground notification
    SingBoxManager.kt    # sing-box config + LibboxStub
  supabase/
    SupabaseClient.kt    # ENABLE_SUPABASE=false by default
    FeatureFlags.kt      # remote flags (offline defaults)
  data/                  # server repository (scaffold)
  parser/                # URI / subscription parser (scaffold)
  ui/                    # Compose UI (scaffold)
```

## Getting started

### Prerequisites

- Android Studio Hedgehog+ / JDK 17 / Android SDK 34
- `ANDROID_HOME` set

### Build

```bash
# Clone
git clone https://github.com/zenmax/vpn.git
cd vpn

# Debug APK
./gradlew assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk

# Install on device / emulator
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

> If `gradlew` is missing, generate it: `gradle wrapper --gradle-version 8.7`

### Run

1. Grant VPN permission when prompted (`VpnService.prepare()`).
2. Select a server (or use the bundled demo entry) and tap **Connect**.
3. Observe notification + `adb logcat -s ZenVpnService SingBoxManager`.

## Supabase (optional)

The app works without Supabase. To enable:

1. In `SupabaseClient.kt` set `ENABLE_SUPABASE = true` (or wire `BuildConfig.ENABLE_SUPABASE`).
2. Add to `app/build.gradle.kts`:
   ```kotlin
   implementation("io.github.jan-tennert.supabase:postgrest-kt:3.x")
   implementation("io.github.jan-tennert.supabase:gotrue-kt:3.x")
   ```
3. Provide `SUPABASE_URL` / `SUPABASE_ANON_KEY` via `local.properties` or `BuildConfig`.
4. Uncomment the real client code in `SupabaseClient.initializeInternal()`.

Feature flags are then hydrated from the `feature_flags` table into `FeatureFlags`.

## Replacing the libbox stub

1. Add the `libbox` AAR (e.g. `io.nekohasekai:libbox:1.11.x`) as a dependency.
2. Replace `SingBoxManager.LibboxStub` with:
   ```kotlin
   val svc = Libbox.newService(configJson, platformInterface)
   svc.start()
   ```
3. Pass the TUN fd via `svc.setTunFd(fd)` / platform interface.

No changes to `ZenVpnService` are needed.

## CI

Workflow: `.github/workflows/build.yml`

- Triggers on push to `main`/`master`/`develop` and on PRs.
- Steps: checkout → JDK 17 → Android SDK → Gradle build → upload APK artifact.
- Artifacts retained 14 days.

## Changelog

See [CHANGELOG.md](CHANGELOG.md).

## License

TBD — all rights reserved until a license is chosen.
