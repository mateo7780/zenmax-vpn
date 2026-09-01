# ZenMax VPN — بکاپ کامل سورس + خلاصه کارهای انجام شده
تاریخ بکاپ: 2026-09-01
نسخه فعلی: 1.0.30 (versionCode 36)
شاخه: main (آخرین کامیت 7a90144)
ریپو: mateo7780/zenmax-vpn

## خلاصه همه کارهای این جلسه (ریشه‌ای و اصولی)

### 1) فیکس شماره بیلد GitHub
- **مشکل ریشه:** کامیت v1.0.27 ادعای 1.0.27 داشت ولی `app/build.gradle.kts` هنوز `versionCode 32 / 1.0.26` بود → APK شماره اشتباه (توی Logs/Settings 1.0.26 می‌افتاد)
- **فیکس:** bump به `36 / 1.0.30` (مرحله‌ای: 34/1.0.28 → 35/1.0.29 → 36/1.0.30)، همگام با CHANGELOG، هدر Logs حالا `vX (code)` کنار تعداد لاگ، و Home/Settings هم همینو نشون میدن

### 2) اتوکانکت (Auto-Connect) — سرور مجازی
- SharedPreferences کلید `auto_connect` در `AppSettings`
- کارت `⚡ Auto — بهترین سرور` در Home (سوییچ) + بالای Servers (سوییچ + دکمه Use Fastest) + تنظیم در Settings
- منطق: وقتی روشنه، Connect به جای `selected` میره روی `fastestReachable (latency>0 کمترین)` و بعد هر تست گروهی auto آپدیت

### 3) دکمه رعد ⚡ برای هر پروفایل (bulk per-profile)
- `ProfilesScreen`: هر کارت پروفایل دکمه `⚡ Test` + spinner + LinearProgress
- `ProfilesViewModel.probeProfileServers(profileId, ...)` اضافه شد
- `Repository.testLatenciesForProfile()` جدید — فقط سرورهای همون profile
- `ServerDao.resetLatenciesForProfile()` + `getFastestReachableByProfile()`
- نتایج قبلی همون پروفایل قبل شروع به `-1` ریست میشه (خواست شما: از صفر شروع)

### 4) فیکس بیلد فیل شده (Unresolved reference: Bolt)
- ریشه: `Icons.Filled.Bolt` و `FlashOn` توی `compose BOM 2024.02.00` core نیستن، فقط توی `icons-extended` هستن
- فیکس اصولی: همه `Icon(Bolt/FlashOn)` → `Text("⚡")` بدون dependency اضافه

### 5) پینگ مثبت کاذب + گیر کردن testing
- **ریشه مثبت کاذب:** تست سرد قبلا فقط `TCP connect` بود → WAF/CDN پورت رو باز نگه می‌داشت و 200ms سبز می‌داد در حالی که TLS رد می‌شد
- **فیکس:** بعد از TCP برای سرورهای TLS/Reality/Trojan/HY2/TUIC یک **TLS handshake واقعی با SNI** (`SSLContext` + `SNIHostName`) انجام میشه؛ فیل → `0`
- **ریشه گیر کردن:** `Socket.connect` تایم‌اوت DNS رو پوشش نمیده → `isTesting=1` برای همیشه
- **فیکس:** هر پراب با `withTimeout(timeout+2s)` محدود، `core urlTest` با `8s` timeout، و `finally` همیشه `clearTesting`
- **سرعت:** timeout `5s→3s` و concurrency `10→20` → 122 سرور ~80s → ~30s
- **سرورهای فیک حجم/تاریخ:** هیچ فیلتر اسمی نشد (به خواست شما) — مثل بقیه میرن توی testing و اگر خرابن تایم‌اوت می‌خورن

### 6) حذف دکمه اضافی
- دکمه دایره‌ای Refresh کنار هر سرور در `ServersScreen` حذف شد؛ فقط `Use/Delete` + نشان `testing` مونده
- تست فقط از طریق ⚡ هر پروفایل

### 7) بهبودهای دیگر
- `LogsScreen` هدر: `v1.0.30 (36)` کنار تعداد
- `SettingsScreen`: سوییچ Auto + نمایش `auto: on/off` در App Info
- `LatencyProbeService`: `probeAll` default `3s`, `probeCold` concurrency 20

## فایل‌های تغییریافته اصلی
- app/build.gradle.kts
- CHANGELOG.md
- app/src/main/java/com/zenmax/vpn/data/ServerDao.kt
- app/src/main/java/com/zenmax/vpn/data/Repository.kt
- app/src/main/java/com/zenmax/vpn/engine/LatencyProbeService.kt
- app/src/main/java/com/zenmax/vpn/ui/HomeScreen.kt
- app/src/main/java/com/zenmax/vpn/ui/ProfilesScreen.kt
- app/src/main/java/com/zenmax/vpn/ui/ServersScreen.kt
- app/src/main/java/com/zenmax/vpn/ui/LogsScreen.kt
- app/src/main/java/com/zenmax/vpn/ui/SettingsScreen.kt
- app/src/main/java/com/zenmax/vpn/viewmodel/ProfilesViewModel.kt

## بیلدهای GitHub این جلسه
- 33543162498 failed (Bolt)
- 33543392650 failed (FlashOn)
- 33543598614 success (Text ⚡)
- 33544765738 in_progress (1.0.29)
- 3354... (1.0.30) — آخرین پوش main 7a90144

## نحوه ریستور
tar -xzf zenmax-vpn-backup-2026-09-01-*.tar.gz
cd zenmax-vpn-latest
./gradlew assembleDebug

