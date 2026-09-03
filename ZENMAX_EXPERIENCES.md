# ZenMax VPN — Complete Experiences & Source Notes
# تاریخ: 2026-09-03 — ورژن نهایی 1.0.62 (68)

## خلاصه پروژه
- Android VPN با hev-socks5-tunnel + sing-box (libbox 1.14.0) + gvisor + Supabase
- ساب: 122 نود = 2 dummy 127.0.0.1 + 60 IP ×2 proto (VLESS+TROJAN)
- GitHub: mateo7780/zenmax-vpn (private), Branch main

## سیر تکامل فیکس‌ها (از CHANGELOG + لاگ‌ها)

### 1.0.41 — 18 race condition
vpnLock, teardownScope, runnerLock, ConcurrentHashMap, Room withTransaction, fileLock

### 1.0.42 — probe-cache isolation
`probe-cache-<ts>.db` + guard فارسی — حل `cache-file: timeout`

### 1.0.45 — hot-swap اولیه (selector pool 100, selectOutbound)
### 1.0.46 — stableTag hash به جای s0..sN (order-independent)
### 1.0.47 — Auto hot-swap با debounce
### 1.0.48 — NavigationRoot attach vpnVm (رفع سکوت return)
### 1.0.49-1.0.50 — fingerprint sanitizer (unsafe -> android/chrome) — بعدا حذف شد
### 1.0.51 — launched first + default unconditional (حل 07:32)
### 1.0.52 — keep all 122 + per-outbound try/catch isolation
### 1.0.53 — all selectable (حذف guard isFakeInfo)
### 1.0.54 — **حذف کامل hot-swap** -> clean reconnect تک outbound (pool حذف, 137KB->4KB)
### 1.0.55 — blink 700->150ms
### 1.0.56 — حذف sanitizer (یدونه فیل = یدونه)
### 1.0.57 — switch when disconnected -> start
### 1.0.58 — vpnJob.isActive اشتباه بود -> isRunning واقعی
### 1.0.59 — cache-file برای VPN اصلی + wait isRunning تا 1.5s
### 1.0.60 — switch فقط engine stop (نه stopSelf) + debounce reset
### 1.0.61 — auto vs manual race: Switching state + 3s cooldown
### 1.0.62 — manual disables Auto, حذف 15s, auto با tolerance 30ms

## ریشه‌یابی‌های کلیدی (با لاگ)

1. **07:18 outbound[99] unsafe** -> یک fp خراب کل 279 pool را checkConfig FAILED کرد -> per-outbound try/catch + بعدا تک outbound
2. **07:32 default s7ab975f9 نادیده** -> selector default fallback به اول -> launched first
3. **08:35 SWITCH ignored** -> vpnJob one-shot بود -> isRunning واقعی
4. **08:52 Already running** -> stop 200ms fire-and-forget -> wait polling
5. **08:52 cache-file timeout** -> experimental جدا برای VPN اصلی
6. **قطع میشه برنمی‌گرده** -> stopVpn stopSelf می‌کرد -> engine-only stop
7. **Auto وسط سوییچ می‌پرید** -> Switching state + 3s cooldown

## معماری نهایی 1.0.62

- **SingBoxManager.generateConfig**: تک outbound (pool empty -> listOf(server)), experimental cache_file disabled با vpn-cache-<ts>.db, clash_api 127.0.0.1:0
- **ZenVpnService.switchServer**: همیشه `stop engine only -> wait isRunning false (1.5s) -> startVpn(new)` , keep service alive, lastStartMs reset
- **ServersViewModel.selectServer**: db.withTransaction atomic, manual -> Auto OFF, lastSwitchMs
- **Navigation Auto**: LaunchedEffect(fastestReachable, isConnected) با Switching guard + lastSwitchMs 3s + tolerance 30ms + debounce 700ms
- **VpnViewModel**: Switching state اضافه, broadcast "switching"
- **LibboxRunner**: gvisor MTU 1280, addDisallowedApplication, isRunning, runnerStopBlocking

## درس‌ها

- stableTag باید همه 24 فیلد را داشته باشد وگرنه dedupe اشتباه
- selector pool روی libbox 1.14 قابل اعتماد نیست -> تک outbound مطمئن‌تر
- vpnJob.isActive برای "VPN روشنه؟" اشتباهه — isRunning واقعی
- stopVpn برای سوییچ نباید stopSelf کند
- تست باید cache جدا داشته باشد حتی با enabled:false
- Auto و manual بدون cooldown می‌جنگند — یا cooldown یا Auto OFF دستی

## فایل‌های کلیدی

- service/SingBoxManager.kt (650 خط) — generateConfig + stableTag 24 فیلد
- service/LibboxRunner.kt — PlatformInterface, TUN, CommandClient
- service/ZenVpnService.kt (430 خط) — switchServer clean reconnect
- viewmodel/ServersViewModel.kt — selectServer + Auto OFF
- ui/Navigation.kt — Auto logic
- viewmodel/VpnViewModel.kt — Switching state
- parser/SubscriptionParser.kt — 122 نود نگه‌داری
- data/ServerFilter.kt — فقط 127.0.0.1 hard fake

## بیلدها

- 1.0.62 (68) 6e13750 — https://github.com/mateo7780/zenmax-vpn/actions/runs/33723827002
- قبل: 1.0.61 ed2649b, 1.0.60 3b58f6b, 1.0.59 fff69d5

## نکات Build

- ./gradlew :app:assembleDebug (JDK 17, Android SDK, NDK arm64-v8a)
- versionCode/versionName در app/build.gradle.kts
- CHANGELOG.md کامل

---
ساخته شده توسط Hermes Agent — تمام سورس + لاگ‌ها + تصمیم‌ها در این زیپ
