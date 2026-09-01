# Changelog

All notable changes to ZenMax VPN are documented here.
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.0.0/) and [Semantic Versioning](https://semver.org/).

## [1.0.36] - 2026-09-01
### Fixed
- **ریشه نهایی گیر کردن تست:** بازنویسی کامل `LatencyProbeService` — `Socket.connect()` و `InetAddress.getByName()` روی JVM غیرقابل لغو هستن و `withTimeout` فقط cooperative cancellation دارد که روی blocking I/O کار نمی‌کند. `CoroutineScope.async` ناstructured هم والد را کنسل نمی‌کند. فیکس: همه blocking I/O روی **raw Java Thread** اجرا می‌شود، `Thread.join(timeout)` واقعاً بعد از تایم‌اوت برمی‌گردد، `Thread.interrupt()` + `socket.close()` ترد را آزاد می‌کند. هیچ سروری دیگر تست را گیر نمی‌اندازد.
### Added
- **سرورهای پروفایل غیرفعال در لیست Servers مخفی می‌شوند:** `ServersViewModel` حالا از `observeAllEnabled()` (JOIN با `profiles.isEnabled=1`) استفاده می‌کند. هنگام غیرفعال کردن پروفایل، سرورهایش خودکار از لیست Servers حذف می‌شوند. `getFastestReachable()` هم فقط سرورهای پروفایل فعال را شامل می‌شود.

## [1.0.35] - 2026-09-01
### Fixed
- **گیر کردن تست (تموم نشدن):** `Socket.connect` و `InetAddress.getByName` بلوکه هستند و `withTimeout` به تنهایی قطعشان نمی‌کند → DNS کند یا سرور نیمه‌مرده، ترد را برای 15-20 ثانیه نگه می‌داشت و `awaitAll` هیچوقت تمام نمی‌شد و `isTesting=1` می‌ماند. فیکس: هر `connect`/resolve در `async(Dispatchers.IO)` جدا با `withTimeoutOrNull(timeout+500ms)` و بستن سوکت در تایم‌اوت؛ `probeCold` هم تایم‌اوت کلی `4*timeout+10s` دارد و باقی jobها را کنسل می‌کند. حالا هیچ سروری تست را برای همیشه گیر نمی‌اندازد.

## [1.0.34] - 2026-09-01
### Added
- **سوییچ فعال/غیرفعال پروفایل:** هر کارت پروفایل حالا سوییچ «فعال» دارد (روشن/خاموش). خاموش = `isEnabled=false` در DB، Badge میشه `off`، دکمه `⚡ Test` غیرفعال و پیام توضیح. `ProfileDao.setEnabled(id, enabled)` + `ProfilesViewModel.toggleProfileEnabled()` اضافه شد.

## [1.0.33] - 2026-09-01
### Fixed
- **ریشه پینگ 0 کاذب (سالم ولی timeout):** TLS handshake سرد با `TrustManager` پیش‌فرض، سرورهای Reality/insecure را حتی با TCP باز، به خاطر cert نامعتبر `0` می‌کرد → بعضی `timeout`ها واقعا کانکت می‌شدن. فیکس: `SSLContext` با `trust-all X509TrustManager` + `endpointIdentification=null` + SNI، و اگر handshake باز هم فیل شد ولی TCP بازه، **TCP latency برگردونده میشه** نه `0`. برای HY2/TUIC (QUIC/UDP) تست UDP (`DatagramSocket.connect`) با fallback به TCP — دیگه TCP-only false-negative ندارن.

## [1.0.32] - 2026-09-01
### Fixed
- **ریشه `testing` کاذب:** `latencyMs == 0` هم برای `testing` هم برای `timeout/مرده` استفاده میشد → `latencyLabel(0) = "testing…"` و رنگ سبز میداد و سرور مرده سبز با لیبل testing می‌موند. فیکس: `0 → "timeout"` قرمز (`Color(0xFFFF5252)`), `-1 → "—"` خاکستری (تست‌نشده)، `>0 → ms`. نشان چرخش `isTesting` حالا تنها نشان واقعی تست است.
- **پینگ سبز ولی کانکت فیل:** توضیح ریشه — تست سرد (VPN خاموش) فقط `TCP + TLS handshake با SNI` را چک می‌کند، `UUID/Reality/password` چک نمی‌شود؛ پس سبز کاذب ممکن است. تست واقعی فقط با VPN روشن از `libbox urlTest → generate_204` است که کل outbound را می‌سنجد.

## [1.0.31] - 2026-09-01
### Added
- **سورت بر اساس پینگ (Servers):** سوییچ «مرتب‌سازی بر اساس پینگ» در بالای لیست Servers. خاموش: ترتیب درج اولیه، روشن: کمترین `latencyMs` اول و `0/-1` (تست‌نشده/ناموفق) آخر؛ انتخاب در `SharedPreferences` ذخیره می‌شود (`sort_by_ping`).

## [1.0.30] - 2026-09-01
### Fixed
- **کندی تست پروفایل:** تایم‌اوت هر سرور `5s → 3s` و هم‌زمانی `10 → 20` شد؛ برای ۱۲۲ سرور از ~۸۰ ثانیه به ~۳۰ ثانیه کاهش یافت. هر پراب با `withTimeout` محدود است.
- **پاک شدن نتایج قبلی:** وقتی ⚡ پروفایل زده می‌شود، قبل شروع تمام `latencyMs` آن پروفایل به `-1` (تست‌نشده) ریست و `isTesting=1` می‌شود؛ نتایج قدیمی نمایش داده نمی‌شود و تست از صفر شروع می‌شود.
