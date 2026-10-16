# معماری — ZenMax VPN

> مرجع فنی: چه چیزی کجاست، چه‌طور کار می‌کند، و چه قواعدی «قفل» هستند.

## ۱) نقشهٔ کد

```
src/                              ← ریشهٔ مخزن گیت (نه پوشهٔ zenmax-vpn)
  app/                            ← اپ اندروید (Kotlin، Compose، Room)
    src/main/java/com/zenmax/vpn/
      cloud/ConfigCloud.kt        ← کلاینت ورکر: پین‌ها، hint، تشخیص اپراتور، تحویل، گزارش‌ها
      cloud/TunnelProxy.kt        ← «تحویل مخفی»: رجیستری SOCKS لوکال روی هستهٔ خودمان (NEW 88613b4)
      data/Repository.kt          ← syncSubscription، سرورها، probe/verify
      data/DnsBootstrap.kt        ← DoH tiered resolver (روی خطوط ایران همهٔ DoH عمومی بسته است)
      parser/SubscriptionParser.kt← fetch + parse ساب‌ها (نقطهٔ تحویل لیست سرورها)
      service/ZenVpnService.kt    ← VpnService/TUN، چرخهٔ اتصال، hot-swap، حالت تحویل مخفی
      service/LibboxRunner.kt     ← libbox، addDisallowedApplication(packageName) ← مهم
      service/SingBoxManager.kt   ← ساخت کانفیگ sing-box (DNS جدید، route، tun + mixed inbound مخفی)
      service/ProbeCoreRunner.kt  ← هستهٔ موقت پروب/تست (SOCKS + allocator پورت)
      ui/CloudProfileHelper.kt    ← یک ردیف Profile که URL آن به /api/mix اپراتور فعلی اشاره می‌کند
      viewmodel/HomeViewModel.kt  ← runOperatorDetect / scheduleOperatorRefresh / watchNetworkForOperator
  worker/zenmax-config.js         ← کل ورکر (API + پنل ادمین + ساخت پلن/میکس)
  .github/workflows/build.yml     ← CI: Build APK → rolling release `latest`
  docs/                           ← همین مستندات
```

## ۲) اپ — اجزای کلیدی

### چرخهٔ اتصال (ZenVpnService)
1. resolve سرورها (DnsBootstrap tiered: DoH → system، با ثبت taint)
2. `SingBoxManager.generateConfig(...)` — تک/چند outbound + گروه urltest (فقط حالت Auto)، DNS جدید sing-box، FakeIP اختیاری
3. **تحویل مخفی:** یک پورت آزاد لوکال گرفته می‌شود (`TunnelProxy.allocatePort()`) و به‌عنوان `hiddenProxyPort` به کانفیگ داده می‌شود → یک inbound از نوع `mixed` روی `127.0.0.1:<port>` اضافه می‌شود
4. `start(config)`؛ اگر **دقیقاً همین inbound** باعث شکست استارت شد، یک‌بار بدون آن دوباره استارت می‌شود (VPN مهم‌تر از کانال مخفی است)
5. بعد از `VPN CONNECTED` → `TunnelProxy.setUp(port)`؛ در `stopVpn` / `stopVpnSync` / هر مسیر توقف → `TunnelProxy.setDown()`
6. hot-swap (تغییر سرور بدون قطعی): پورت جدید برای هستهٔ تازه و `setUp` بعد از reload موفق

### نکتهٔ حیاتی: ترافیک خودِ اپ از تونل خارج است
`LibboxRunner` هنگام ساخت TUN، `addDisallowedApplication(packageName)` می‌زند؛ یعنی سوکت‌های خودِ اپ **از تونل رد نمی‌شوند و مستقیم** به اینترنت می‌روند.
پیامد: روی خطی که اپراتور، TLS با SNI خاص (مثل `*.workers.dev`) را ریست می‌کند، **هم تحویل لیست و هم hint اپراتور مستقیم می‌شکنند** — دقیقاً همان چیزی که روی هات‌اسپات ایرانسل دیده شد. راه‌حل: تحویل مخفی (پایین).

### تحویل مخفی (TunnelProxy) — چرا و چگونه
- **چرا:** بدنهٔ HTTPS از قبل رمز است؛ چیزی که فیلتر می‌بیند فقط **IP مقصد + SNI (نام هاست)** است. پس «مخفی‌کردن لیست» یعنی نام هاست دیده نشود، نه رمزگذاری بیشتر.
- **چگونه:** اپ درخواست‌هایش به ورکر را (لیست/اپراتورها/گزارش/مصرف) اول **از داخل تونل خودمان** می‌فرستد: OkHttp → `127.0.0.1:<port>` (SOCKS) → هستهٔ sing-box → سرور خودمان → کلادفلیر. اپراتور فقط یک جریان رمزشده به سرور خودت را می‌بیند.
- **جزئیات فنی مهم (اثبات‌شده):**
  - OkHttp 4.12 برای پروکسی SOCKS، **هاست‌نیم مقصد را حل‌نشده** به پروکسی می‌دهد (`RouteSelector` → `InetSocketAddress.createUnresolved`)؛ یعنی DNS را هسته/سرور خروجی انجام می‌دهد، نه resolver مسموم اپراتور.
  - در sing-box (dial fields): برای outboundهای غیر-direct، `domain_resolver` فقط به **آدرس خود سرور پروکسی** مربوط است؛ دامنهٔ مقصد به سرور پروکسی **پاس داده می‌شود**. پس lookup و درخواست هر دو آن‌طرف مرز انجام می‌شوند.
- **قاعده‌های تغییرناپذیر:**
  - **hint اپراتور (`/api/operator-hint`) همیشه مستقیم** است (`hintClient` بدون پروکسی). اگر از تونل برود، ASN سرور خروجی را به‌جای نت کاربر گزارش می‌کند.
  - `setUp` فقط بعد از «وصل شدن واقعی هسته»؛ `setDown` در همهٔ مسیرهای توقف.
  - اگر کانفیگ بدون لسنر باشد (`hiddenProxyPort = 0`)، `TunnelProxy.isUp` هرگز true نمی‌شود.
- **محدودیت:** برای «تحویل مخفی» باید حداقل یک‌بار وصل شوی (کانفیگ موجود لازم است). حالت «نصب تازه روی نت بسته» با دامنهٔ اختصاصی حل می‌شود (نقشهٔ راه).

### تحویل لیست سرورها (جریان واقعی)
```
دکمهٔ «دریافت سرورها»
 → CloudProfileHelper.currentUrl()  = <base>/api/mix?op=<operator>&format=text&device=...
 → Repository.syncSubscription(url) → SubscriptionParser.fetchAndParse(url)
     ۱) تلاش مستقیم (client با پین‌ها)
     ۲) اگر شکست خورد و TunnelProxy.isUp → همان درخواست از داخل تونل
        (لاگ: "list delivered INSIDE the tunnel (direct path is blocked)")
 → parse → درج سرورها در Room (سمنتیک قبلی: fetch خالی، سرورها را پاک نمی‌کند)
```
> هدر `x-policy-rev` از پاسخ خوانده و note می‌شود (بماند).

### تشخیص اپراتور (زنجیرهٔ قطعی)
مرجع: `ConfigCloud.detectOperator` — **برچسب = هویت SIM** (پایدار)، مسیر واقعی egress جداگانه ثبت می‌شود.

**CELLULAR (داده از سیم‌کارت):**
1. MCC/MNC سیم‌کارت **داده** (data SIM)
2. MCC/MNC سیم‌کارت دیگر (سیم‌کارت دیگری که در گوشی است)
3. نام سیم‌کارت داده (SPN/carrier name، با aliasها)
4. نام سیم‌کارت دیگر
5. کد شبکهٔ serving (registered network code)
6. نام شبکهٔ serving
7. hint IP→ASN (فقط اگر هیچ‌کدام جواب نداد؛ همیشه DIRECT)
8. `general`

**NON-CELLULAR (Wi-Fi / هات‌اسپات):** تصمیم را **hint خانگی** می‌گیرد؛ یعنی ASN مسیری که ترافیک واقعاً از آن بیرون می‌رود (مثلاً وای‌فای خانه روی RighTel AS57218 → `rightel`).

> Hotspot یعنی گوشیِ میزبان، شبکهٔ خودش را share می‌کند؛ اپراتورِ درست همان **egress** است، نه سیم‌کارت خودت. پس روی هات‌اسپات ایرانسل باید `mtn` / `AS44244` بیاید — به شرطی که hint قابل دریافت باشد (وگرنه همان شبکه است ولی برچسب از حافظهٔ قبلی/عمومی می‌ماند؛ این چیزی است که فاز بعدی حل می‌کند).

#### جدول MCC/MNC (کد، در `ConfigCloud.operatorForMccMnc`)
MCC ایران = `432`. نگاشت (MNC خام بدون صفر ابتدایی نرمال می‌شود):
`11→mci` · `35→mtn` · `08,50→sht` · `10→sam` · `20,21→rightel` · `40,44→mobinnet` · `09,12,13,46→hiweb` · `51→pishgaman` · `52→asiatech` · `32,70,71,99→mkh (مخابرات/TCI)`
کدهای MVNO بی‌برند عمداً `null` برمی‌گردانند تا به سبد اشتباه نروند (fallback به نام/عمومی). MNC خام برگردانده می‌شود چون **کلید حافظهٔ per-net** است (`cell/<MNC>`).

#### جدول ASN (ASN-first؛ در ورکر `ASN_OPERATOR`)
`44244→mtn` · `197207→mci` · `57218→rightel` · `31549→sht` · `43754→asiatech` · `16322,60976→parsonline` · `50810→mobinnet`
- فقط ASNهای **تأییدشده (RIPE/PeeringDB)**؛ HiWEB / Pishgaman / مخابرات عمداً غایب‌اند (AS اشتباه = برچسب غلط برای کل یک شبکه).
- در نبود ASN شناخته‌شده، تطبیق نام سازمان (org) از CF انجام می‌شود (`irancell|iran cell|mtn` → mtn، `mobile communication|mcci|mci|hamrah` → mci، …).
- ابزارهای بررسی ASN که **کار می‌کنند:** `stat.ripe.net/data/as-overview`، `api.hackertarget.com/aslookup`، `api.peeringdb.com/api/net?name__contains=…`.
- چیزهایی که کار **نمی‌کنند/گمراه‌کننده‌اند:** `bgpview.io` (خالی)، فیلتر `country=IR` در PeeringDB (نادیده گرفته می‌شود)، `AS43989 EHIWEB` ایتالیایی است نه HiWEB ایران.

#### حافظهٔ egress (اتمیک) و کلیدهای زمانی
- رکورد `EgressInfo` اتمیک است: درخواست ناموفق هیچ‌چیز را خراب نمی‌کند؛ جواب تازه جای قبلی را می‌گیرد؛ «general» تازه فقط وقتی ثبت می‌شود که روی **همان شبکه** اندازه‌گیری شده باشد.
- `HINT_OK_TTL_MS` = ۱۰ دقیقه، `HINT_RETRY_MS` = ۹۰ ثانیه؛ `netIdentity` = نوع ترانسپورت + `networkHandle`.
- hint فقط وقتی زده می‌شود که `!tunnelUp` باشد (وگرنه ASN تونل را می‌گیرد).
- تشخیص‌ها (برای لاگ): `egressNet/egressAgeS/egressOk/thisNet/lastTryS/lastTryOk/tunnelProxy`.

### Zero-DNS bootstrap (پین‌های ورکر)
مشکل دیده‌شده روی خطوط ایران: سیستم-DNS برای `*.workers.dev` مسموم/NXDOMAIN است **و** DoHهای عمومی بسته‌اند.
راه‌حل (`ConfigCloud.PINNED_EDGE_IPS`): هاست‌های `*.workers.dev` **هیچ‌وقت DNS نمی‌شوند**؛ مستقیم IPهای لبهٔ کلادفلیر امتحان می‌شوند (کلادفلیر هر سایت/ورکر را روی هر IP لبه با SNI سرو می‌کند):
```
104.21.54.6، 172.67.221.237   ← A-های همین ورکر (اندازه‌گیری‌شده)
104.16.0.1، 104.17.0.1        ← IPهای عمومی لبه (fallback)
+ در آخر: جواب DNS سیستم (آخرین شانس روی نت‌هایی که فقط رنج لبه بسته است)
```
- TLS hostname verification همیشه فعال است → IP مسموم/خصمانه نمی‌تواند جعل کند؛ فقط fail می‌شود.
- **قواعد سیاستی (کلادفلیر):** SNI/Host همیشه هاست خودمان؛ فقط IP کلادفلیر؛ بدون domain fronting؛ هیچ IP غیرکلادفلیر به این لیست اضافه نشود (توضیح کامل: `CLOUDFLARE-POLICY-FA.md`).

## ۳) ورکر (`worker/zenmax-config.js`) — پلن کنترل

### endpointها (خلاصه)
- عمومی: `/health` · `/api/operators` · `/api/operator-hint` · `/api/lists` · `/api/configs` · `/api/mix` · `/api/report` · `/api/reports` · `/api/usage` · `/api/brain`
- ادمین (با توکن): `/admin/` (پنل HTML) + `/admin/operators|sweep|configs/(top|add|list|disable|nuke)|sources/(add|refresh|toggle|delete|update|reset)|devices/(block|unblock|delete|quota|reset-usage|delete-block)|settings|rules|stats|insights|crowd/reset|audit`

### سمنتیک‌های قفل‌شده (دست نزن)
- **سلامت per-operator:** جدول `config_health(config_hash, operator, miss_count, verdict, updated_at)` مرجع است؛ آستانهٔ مرگ هر اپراتور 1..10 (در جدول `operators.death_threshold`).
- **میکس (`/api/mix`):** proven = زنده + برای همان اپراتور مرده نباشد + `score > proven_score_min` (پیش‌فرض 0.15)؛ به‌علاوه چند untested؛ «تور نجات» هرگز خالی نمی‌ماند.
- **TTL هرگز `stale` سراسری نمی‌نویسد**؛ `sweepGlobalDeath` فقط وقتی همهٔ اپراتورهای فعال «مرده» بگویند `stale=1` می‌زند و ردیف‌های stale را احیا می‌کند (`POST /admin/sweep`).
- **حالت‌های تأخیر:** `NULL` = تست‌نشده، `-1/-2` معناهای خاص خودشان را دارند — هیچ‌جا بازتعریف نشوند.
- **حساب‌های دسترسی:** دستگاه block/unblock، quota، audit — همه بمانند.

### جدول‌های D1 (کاربردی)
`configs` · `config_stats` · `config_health` · `reports` · `devices` · `usage_daily` · `operators` · `settings` · `device_quota` · `blocked_devices` · `admin_audit` · `assignments`

## ۴) تله‌ها و درس‌های فنی (خلاصه؛ جزئیات در HISTORY-FA)
- libbox 1.14: فقط stack = `gvisor`، MTU سقف ۱۲۸۰، `experimental.cache_file` باید مسیر ثابت داشته باشد (فایل per-start، FakeIP را می‌پرانَد).
- `android.util.Base64` با فلگ URL_SAFE کاراکترهای `+`/`/` را بی‌صدا حذف می‌کند → decode چندحالته + امتیازدهی.
- کانفیگ sing-box باید **فرمت جدید DNS** (1.12+) باشد؛ فرمت قدیمی در 1.13+ FATAL است.
- `route.default_domain_resolver` برای resolve آدرس خود سرور پروکسی است (bootstrap)، نه دامنهٔ مقصد.
- برای testing/probe: هستهٔ موقت + allocator پورت (`ProbeCoreRunner.allocatePort`)، و تست‌ها وقتی VPN روشن است باید از مسیر جدا انجام شوند (اپ از تونل خارج است، پس پروب‌ها معتبر می‌مانند).
