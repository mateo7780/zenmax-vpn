# Changelog

All notable changes to ZenMax VPN are documented here.
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.0.0/) and [Semantic Versioning](https://semver.org/).

## [1.0.35] - 2026-09-01
### Fixed
- **ریشه گیر کردن تست (تموم نشدن):** `Socket.connect` و `InetAddress.getByName` بلوکه هستند و `withTimeout` به تنهایی قطعشان نمی‌کند → DNS کند یا سرور نیمه‌مرده، ترد را برای 15-20 ثانیه نگه می‌داشت و `awaitAll` هیچوقت تمام نمی‌شد و `isTesting=1` می‌ماند. فیکس: هر `connect`/resolve در `async(Dispatchers.IO)` جدا با `withTimeoutOrNull(timeout+500ms)` و بستن سوکت در تایم‌اوت؛ `probeCold` هم تایم‌اوت کلی `4*timeout+10s` دارد و باقی jobها را کنسل می‌کند. حالا هیچ سروری تست را برای همیشه گیر نمی‌اندازد.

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

## [1.0.29] - 2026-09-01
### Fixed
- **ریشه‌ای پینگ کاذب:** تست سرد قبلاً فقط `TCP connect` بود → سرور مرده هم که CDN/WAF پورت رو باز نگه داشته بود `200ms` مثبت کاذب می‌داد. حالا برای هر سرور TLS/Reality/Trojan/HY2/TUIC بعد از TCP، **هندشیک TLS با SNI** هم انجام میشه؛ اگر هندشیک رد بشه نتیجه `0` (قرمز) برمی‌گرده. پورت‌های غیر-TLS همچنان TCP هستن. تایم‌اوت کل پراب از `15s` به `5s` کاهش یافت.
- **گیر کردن روی testing:** `Socket.connect` تایم‌اوت DNS رو پوشش نمیده → بعضی هاست‌ها برای همیشه `isTesting=1` می‌موندن. حالا کل پراب هر سرور با `withTimeout(timeout+2s)` محدود شده و `core urlTest` هم `8s` تایم‌اوت دارد؛ `finally` همیشه `clearTesting` می‌کند.
- **دکمه اضافی:** دکمه دایره‌ای ریست کنار هر سرور در `ServersScreen` حذف شد — تست فقط از طریق دکمه ⚡ هر پروفایل (یا Auto) انجام می‌شود؛ کارت سرور حالا فقط `Use/Delete` + نشان `testing` دارد.

## [1.0.28] - 2026-09-01
### Added
- **اتوکانکت (Auto-Connect):** سرور مجازی «⚡ Auto — بهترین سرور» در Home و بالای لیست Servers. وقتی روشنه، اتصال به‌طور خودکار سریع‌ترین سرور قابل دسترس (`latencyMs > 0` کمترین) را انتخاب می‌کند — بعد از هر تست گروهی هم auto به‌روزرسانی می‌شود.
- **دکمه رعدوبرق ⚡ برای هر پروفایل:** کارت هر پروفایل یک دکمه ⚡ دارد که فقط سرورهای همان پروفایل را با تست واقعی (VPN روشن: `libbox urlTest` / VPN خاموش: TCP ping موازی تا ۱۰ همزمان) بررسی می‌کند، با نمایش زنده latency و درصد پیشرفت.

### Fixed
- **شماره بیلد:** `versionCode 33 → 34` و `versionName 1.0.27 → 1.0.28` همگام با CHANGELOG شد؛ نمایش بیلد در Logs و Settings و لاگ استارت اپ یکسان است.

## [1.0.27] - 2026-09-01
### Added
- **تست تأخیر واقعی ⚡:** دکمه رعدوبرق — وقتی VPN روشن است از `libbox CommandClient.urlTest → generate_204` واقعی استفاده می‌کند، وگرنه fallback به TCP ping سرد. نتایج با `lastProbeSource/isTesting/latencyDirty` در DB ذخیره و زنده به UI می‌آید.

## [1.0.26] - 2026-09-01
### Fixed
- **ریشه‌ای — فقط ۳۴ سرور از ۱۲۲**: دیکودر `android.util.Base64` با فلگ `URL_SAFE` به جای خطا دادن روی `+` و `/`، اونا رو **ساکت حذف میکنه** (SKIP از سورس AOSP تأیید شد) → کل بایت‌های بعدش شیفت میخورن → ساب خراب و فقط ~۳۴ خط تصادفی سالم میمونه. حالا پارسر الفبای واقعی ورودی رو تشخیص میده (`+`/`/` یا `-_`) و ۶ حالت دیکد رو امتحان میکنه و اونی که بیشترین لینک سالم بده برمی‌داره.
- تأیید با شبیه‌سازی دقیق AOSP: ورودی استاندارد base64 → دقیقاً ۳۴ خط خراب (همون عدد گزارش‌شده)، بعد فیکس → ۱۲۲/۱۲۲ سالم.

## [1.0.25] - 2026-09-01
### Fixed
- **نام باینری `RBSV7FR...&`**: هر تگ حاوی `&`/`{`/`}` یا رشته‌ی ۱۶+ کاراکتری بدون فاصله که فقط `A-Za-z0-9+/\-_` باشه به عنوان باینری تشخیص داده میشه → fallback به `host:port` به جای نمایش `RBSV...`. شامل ترمیم UI برای رکوردهای قدیمی هم.

## [1.0.24] - 2026-09-01
### Fixed
- **پرچم‌ها (ریشه‌ای)**: ترتیب ترمیم عوض شد — اول `ISO_8859_1→UTF_8` (برای حالت `ð\x9F\x87...` با کنترل‌کد)، بعد `strip ð` (برای حالت `ð🇩ð🇪` با ایموجی). قبلاً `strip` زود برمی‌گشت و هنوز کنترل‌کد داشت.

## [1.0.23] - 2026-09-01
### Added
- **اسم طولانی**: کارت سرور `maxLines=1` با `…` می‌مونه و با تپ روی اسم، دیالوگ «Server name» کل اسم (📊/پرچم/فارسی طولانی) رو نشون میده — هم در Home و هم در Servers.

## [1.0.22] - 2026-09-01
### Fixed
- **پرچم‌ها**: `ð🇧ð🇪`/`ð🇦ð🇪` که ناشی از mojibake بایت‌ UTF-8 پرچم بود حالا با `replace("ð","")` به `🇧🇪`/`🇦🇪` اصلی ترمیم میشه — هم در parser (ذخیره) و هم در displayName (نمایش رکوردهای قبلی بدون re-import).

## [1.0.21] - 2026-09-01
### Fixed
- **ریشه بیلد**: همه `\x` غیرمجاز کاتلین (`[\x00-\x1F]` etc) به `\u0000` و `filter { it.code }` تبدیل شد — شامل `ZenMaxApplication.kt` هم.
- **فیلتر ایمن نام**: هر تگ با کاراکتر خطرناک (کنترل‌کد `\u0000-\u001F`/`\u007F-\u009F`، `�`/`⬧`) تمیز میشه ولی فارسی/ایموجی/انگلیسی سالم می‌مونه. فقط اگه بعد تمیزکاری هیچی نمونه می‌ره رو `host:port`. طول هم محدود به نمایش `maxLines=1`.

## [1.0.20] - 2026-09-01
### Fixed
- **نام سرورها (Karing-parity)**: هر نامی که ذخیره شده (فارسی/ایموجی/انگلیسی) حالا درست خونده میشه — `+` حفظ میشه، یکبار URL-decode، تلاش Base64، ترمیم mojibake `ISO-8859-1→UTF-8` (مثل `Ã`/`Â`)، و در آخر فقط کاراکترهای باینری `�`/`⬧` پاک میشن نه کل اسم. فقط اگه واقعاً چیزی نمونه می‌ره رو `host:port`. قبلاً هر تگ با یه `⬧` می‌افتاد رو IP.
- **بیلد فیکس**: خطای `Illegal escape '\s'` در `SubscriptionParser:472` با `filterNot { isWhitespace() }` حل شد.

## [1.0.19] - 2026-09-01

### Fixed — Server name handling exactly like Karing
- **Karing parity:** `Uri.decodeComponent` once (with '+' preserved) — same as Karing's `updateRemarkByText` (`try { remarks = Uri.decodeComponent(remarks) }`). Previous `URLDecoder` turned '+' into space.
- **Strict fallback:** any name containing replacement chars (`�`/`⬧`/control) is considered invalid → fallback to `host:port` instead of showing `B⬧##...`. Matches Karing's behaviour where failed decode falls back to `url.host`. Works for both new imports and already-stored garbled rows (UI `displayName()` recovers from `rawUri` or shows `address`).
- **Vmess `ps`:** percent-encoded `ps` now decoded once, same as Karing.

## [1.0.18] - 2026-09-01

### Added — Aggressive anti-filter mode (opt-in)
- **Settings screen (new):** bottom nav now has 5 tabs — Home / Profiles / Servers / Logs / **Settings**.
- **TCP `fragment` toggle (default OFF):** when enabled, `tls.fragment: true` is added to all **plain-TLS** outbounds (VLESS/VMess/Trojan). Splits TCP packets + 50-200ms jitter so DPI must reassemble the stream — the extra S-rank bypass for "اختلال سراسری". `record_fragment` stays always-on (fast, covers 80% SNI-throttle cases). Reality outbounds never get fragmented (same skip as `record_fragment`).
- Wiring: `AppSettings` (`zenmax_settings` SharedPreferences) + `SingBoxManager.generateConfig(..., enableFragment)` + `ZenVpnService` reads the pref at connect time.

### Fixed — Server name display
- **`ServersScreen` / `HomeScreen` double-port bug:** `Server.address` is already `host:port`; code did `address + ":" + port` → `host:port:port`. Fixed to `address` only. Server names (`remark`/`ps`/`#tag`) now show correctly.

### Verified
- Config still passes `sing-box check` for all 7 shapes; new `fragment` field is inside `tls` (boolean, sing-box 1.12+) — only on plain-TLS.

## [1.0.17] - 2026-08-31

### Changed — YouTube Shorts / feed latency in browsers
- **`dns.strategy: "ipv4_only"`:** halves DNS round-trips per new host
  (A+AAAA → A only). Shorts/feeds open many fresh connections to different
  googlevideo CDN hosts — each saved lookup shortens time-to-first-frame and
  helps YouTube's early quality decision pick HD instead of starting at 360p.
  Long videos were unaffected (single persistent connection).
- Config verified with sing-box check 1.13.21: 7/7 shapes pass.

## [1.0.16] - 2026-08-31

### Fixed — "کرم ریختن" آپلود (upload degradation / stalling)
- **TUN MTU 1500 → 1280 (PMTUD black hole):** Iranian carriers filter ICMP
  "Fragmentation Needed", so 1500-byte packets silently drop mid-path and large
  uploads/downloads stall while small requests work. 1280 is the RFC 8200
  minimum every IPv6-capable path must carry — packets always fit.
  `openTun` cap lowered to match. WireGuard already used 1280 for the same reason.
- **`record_fragment: true` on all plain-TLS outbounds (anti-SNI-throttle):**
  splits the TLS handshake across multiple records so cheap DPI can't read the
  SNI from the first record — the mechanism Iran uses to tag flows for
  SNI-based upload throttling (net4people/bbs#171, #628). Server sees normal TLS.
- **uTLS fingerprint defaults to `android`** when the subscription has no `fp=`
  (most natural ClientHello for an Android app). Reality keeps uTLS with
  `chrome` default (Reality REQUIRES uTLS enabled — verified via sing-box check).
- **Hysteria2 note:** QUIC-based protocols are structurally immune to the PMTUD
  black hole (they probe MTU in the data layer) — use HY2 servers for upload-heavy
  work when TCP routes degrade.

### Verified
- sing-box check 1.13.21: 7/7 shapes pass (vmess-ws/frag, vless-reality+utls,
  hysteria2+obfs, trojan/frag, shadowsocks, tuic, vmess-grpc/frag) at MTU 1280.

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
