# Changelog

All notable changes to ZenMax VPN are documented here.
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.0.0/) and [Semantic Versioning](https://semver.org/).

## [1.1.36] - 2026-09-11

### Test — ایزوله: دستور بدون فرگمنت

- فرگمنت دستور لینک موقتاً خاموش (فقط Raw+cipher). اگه پترنیها وصل شد قاتل شکل فرگمنت است؛ اگه نه ترتیب/set cipher. بیلد تشخیصی، ماندگار نیست.

## [1.1.35] - 2026-09-11

### Fixed — cipherهای ناشناس sing-box کل تکه را می‌کشت

- لاگ میدانی: `cs=` لینک اسم‌هایی داشت که sing-box نمی‌شناسد (SHA256-CBC) و یک مقدار بد کل کانفیگ تکه را می‌انداخت (0/47). حالا فقط اسم‌های تست‌شده قبول می‌شوند.
- sanitize بی‌خود برای سرورهای Raw لاگ نمی‌ریزد.

## [1.1.34] - 2026-09-10

### Added — دستور تک‌سروره، این بار gated (فقط لینک دستور‌دار)

- ساب‌های تقویت‌شده (PattNG-style: `fp=unsafe|none` + `fm=` + `cs=`) حالا دستور خودشان را می‌گیرند: Raw تک‌سروره، فرگمنت force، cipher از لینک. سوییچ‌ها لازم نیست.
- لینک‌های ساده دقیقاً مثل قبل می‌مانند (تغییر صفر) — سرعت 1.1.17 حفظ می‌شود. Reality دست‌نخورده.

## [1.1.33] - 2026-09-10

### Added — سوییچ QUIC + انتخاب DNS + بوت‌استرپ DoH

- سوییچ QUIC (پیش‌فرض روشن): خاموش = همه‌چیز از TCP پایدار.
- انتخاب DNS (خودکار/Cloudflare/Google/Quad9/AdGuard/دلخواه): هم DNS داخل تونل، هم resolve دامنه سرور. خودکار سریع‌ترین را مسابقه می‌دهد (کش ۱۰ دقیقه).
- بوت‌استرپ DoH: دامنه سرور با DoH پین‌شده resolve می‌شود (نه DNS سیستم) — مسمومیت DNS دیگر تونل را نمی‌خواباند. fail-open و کش‌شده.

## [1.1.32] - 2026-09-10

### Changed — مرتب‌سازی رفت تو پروفایلز، پینگ هوم برجسته

- دکمه همبرگری (Servers) از بالای پروفایلز حذف شد؛ جاش دکمه Sort که مرتب‌سازی بر اساس پینگ را تاگل می‌کند (رنگی=روشن). سوییچ sort از تنظیمات حذف شد.
- عدد پینگ هوم Bold و رنگی شد (همان جا و سایز).

## [1.1.31] - 2026-09-10

### Fixed — کارت پینگ کوچک + آپدیت بعد تست تکی

- کارت پینگ هوم کوچک شد: فقط عدد (قبلاً کارت بزرگ بود).
- تست تکی حالا عدد کارت را عوض می‌کند (هوم و پروفایلز): نمونه verify در DB نوشته می‌شود (بدون دوباره‌شماری امتیاز). علت باگ: مسیر موفق latency نمی‌نوشت، فقط fail می‌نوشت.

## [1.1.30] - 2026-09-10

### Changed — برگرداندن سرورهای اطلاعاتی + فیکس به‌هم‌ریختگی UI

- دو نود اطلاعاتی ساب (حجم مصرفی و تاریخ انقضا) برگشتن: دیده می‌شن، تست می‌شن، قابل انتخابن. حالت خودکار طبق معمول نادیده‌شون می‌گیره.
- نوار بالای لاگز: هر ۵ دکمه (از جمله سطل آشغال) همیشه جا می‌شن؛ برچسب «نمای لحظه‌ای» رفت توی نوار جدا.
- دکمه‌های دیالوگ هشدار اتصال عمودی شدن (روی صفحه باریک از کادر بیرون نمی‌زنن).
- رشته‌های قاطی فارسی/انگلیسی که به‌هم‌ریخته رندر می‌شدن یکدست فارسی شدن.

## [1.1.29] - 2026-09-10

### Changed — بازخورد کاربر روی 1.1.28

- کارت Home همیشه اسم سرور را نشان می‌دهد (دیگر «Not tested yet» جای اسم نیست).
- کارت پینگ درشت و لمسی شد: تپ = تست دستی همان سرور با نمایش «در حال تست…».
- تب Servers از نوار پایین حذف شد (خلوت‌سازی؛ مسیرش برای ناوبری داخلی سر جاست).
- اسلایدر MTU پیوسته و نرم شد (بدون پله).

## [1.1.28] - 2026-09-10

### Changed — تجربه کاربری (فقط رشته‌ها و UI، بدون تغییر منطق)

- وضعیت Switching دیگر «Connected» نشان نمی‌دهد («در حال جابه‌جایی…» با رنگ جدا).
- علت شکست اتصال نمایش داده می‌شود («ناموفق بود: <علت>»).
- اتصال دستی به سرور مرده/تست‌نشده با دیالوگ هشدار و گزینه «سریع‌ترین سالم».
- صفحه Servers به نوار پایین برگشت؛ صفحه خالی‌اش دکمه «افزودن پروفایل» دارد.
- توضیحات ضدفیلتر به فارسی ساده (هم‌پوشانی گزینه‌ها + اعمال از اتصال بعدی).
- نام «اتصال خودکار — سریع‌ترین سرور» در هر سه صفحه یکسان شد.
- لاگ: برچسب «نمای لحظه‌ای»، تپ برای باز/جمع هر خط، متن قابل انتخاب.
- حذف سرور/پروفایل فعال هشدار «اتصال فعلی قطع می‌شود» می‌دهد.
- فوتر MTU مقدار واقعی را نشان می‌دهد؛ اسلایدر حین درگ ذخیره می‌شود.
- افسانه یکتا: تست‌نشده «—»، مرده «failed»؛ چیپ پینگ دیگر چیزی را قایم نمی‌کند.

## [1.1.27] - 2026-09-10

### Fixed — تقویت منطق انتخاب و امتیاز سرور (بدون تغییر رفتار اتصال)

- اتصال خودکار دیگر روی سرور تست‌نشده نمی‌افتد (فالبک fastest فقط latency واقعی).
- فچ خالی/خراب سابسکریپشن دیگر کل لیست و تاریخچه را پاک نمی‌کند.
- حذف+درج سابسکریپشن در تراکنش (add و refresh) — کرش وسط کار لیست خالی نمی‌سازد.
- ادغام نتایج probe تازه را نگه می‌دارد (قبلاً کهنه برنده می‌شد)؛ شمارش «زنبیل» فقط سرور تازه.
- هر verify فقط یک برد ثبت می‌کند (قبلاً دو بار)؛ استامپ تازگی با پینگ کهنه زده نمی‌شود.
- سرور TCP-refused (RST) همان‌جا مرده ثبت می‌شود، تایم‌اوت واقعی خنثی می‌ماند.
- ساخت پروفایل تکراری در sync هم‌زمان بسته شد (میوتکس فاز resolve).
- فیلتر نود فیک (127.0.0.1) در همه مسیرهای add/refresh واقعاً اعمال می‌شود.
- پارس هاست IPv6 براکتی ([::1]:port)؛ هاست خالی دیگر رکورد خراب نمی‌سازد.
- فلگ راه‌دور ۱/۰ و رشته‌ای فهمیده می‌شود؛ استاب آفلاین null برمی‌گرداند.
- تست اتصال https می‌شود؛ گارد canAct و پیام فارسی برای مجوز VPN؛ پیام «اتو خاموش شد» دیگر رونویسی نمی‌شود؛ وضعیت disconnecting نگاشت شد؛ select نامعتبر انتخاب را پاک نمی‌کند.

### Reverted — برگشت 1.1.26 (بیلد ریجکت‌شده)

- استثنای QUIC یوتیوب (1.1.26) برگردانده شد — رفتار QUIC دقیقاً مثل 1.1.25 (بلوک سراسری + فالبک TCP).

## [1.1.26] - 2026-09-10

### Changed — استثنای QUIC برای یوتیوب

- QUIC همچنان همه‌جا بسته است، به‌جز دامنه‌های ویدیوی گوگل (googlevideo/youtube/ytimg/ggpht) که به proxy می‌روند. جایی که UDP سالمه پرواز می‌کند، جایی که نیست خودِ اپ یوتیوب برمی‌گردد روی TCP.

## [1.1.25] - 2026-09-09

### Changed — آیکون ZENMAX + امضای release واقعی

- آیکون لانچر از لوگوی ZENMAX (سپر، ۱۱۳KB) — جایگزین آیکون پیش‌فرض سیستم.
- بیلد release حالا با کلید release امضا می‌شود (قبلاً debug) — هشدار Play Protect کم می‌شود. توجه: چون امضا عوض شده، کاربران فعلی **یک بار reinstall تمیز** لازم دارند (آپدیت مستقیم رد می‌شود).

## [1.1.24] - 2026-09-09

### Changed — bypass بدون هیچ فرگمنتی

- DPI bypass حالا فقط Raw + cipher است، هیچ fragment/record_fragment فعال نمی‌کند. فرگمنت فقط با aggressive یا سوییچ record_fragment.

## [1.1.23] - 2026-09-09

### Added — سوییچ جدا برای record_fragment + توضیحات درست

- record_fragment حالا سوییچ خودش را دارد (پیش‌فرض خاموش). aggressive/bypass هم برش می‌گردانند.
- متن همه سوییچ‌ها بازنویسی شد (دیفالت‌ها و اثر هر کدام دقیق). دیگر چیزی مثل «همیشه‌روشن» دروغ نیست.

## [1.1.22] - 2026-09-09

### Changed — record_fragment پیش‌فرض خاموش + MTU دستی

- record_fragment دیگر همیشه‌روشن نیست (فقط با aggressive/bypass). handshake پیش‌فرض حالا ساده و سریع است — همان چیزی که ایرانسل را رد کرد.
- کادر MTU در تنظیمات: اسلایدر 1280 تا 1500، پیش‌فرض 1280. روی وصل بعدی اعمال می‌شود.

## [1.1.21] - 2026-09-09

### Added — سوییچ Clean handshake (تشخیصی، پیش‌فرض خاموش)

- لاگ ایرانسل نشان داد handshake ما (uTLS/fragment) فوری RST می‌خورد در حالی که Karing رد می‌شود. این سوییچ ClientHello خام Go می‌سازد (بدون utls/cipher/fragment) تا معلوم شود قاتل امضای فرار است یا نه.
- روی همه مسیرها اثر می‌گذارد (probe، verify، VPN) چون از addTls خوانده می‌شود.

## [1.1.20] - 2026-09-09

### Added — خروجی armv7 کنار arm64

- بیلد جدا برای `armeabi-v7a` (گوشی‌های قدیمی ۳۲بیتی) کنار `arm64-v8a`. هر دو تو ریلیز rolling + سورس.
- versionCode جدا per-ABI (v7a=...1، v8a=...2) تا آپدیت هر ترک درست بیاید.
- minSdk همان 26 (اندروید 8 به بالا) برای هر دو ABI.

## [1.1.19] - 2026-09-09

### Reverted — بازگشت کامل 1.1.18 (کد = 1.1.17)

- دلیل: افت شدید سرعت با فرگمنت همیشه‌روشن. دستور تک‌سروره و پیش‌فرض روشن فعلاً کنار گذاشته شد.
- نسخه جلو رفته (125) تا روی 1.1.18 هم آپدیت بیاید — دانگرید نیست.

## [1.1.17] - 2026-09-09

### Changed — تی‌سی‌پی تکه‌ای + شرط تاریخچه برای پله اول

- **جاروی کامل اول کار حذف شد:** قبلاً کل لیست (~۱۷۹۷) با ۱۲۸ موازی غربال می‌شد (~۴۰ ثانیه) و دروازه همه تکه‌ها بود. حالا هر تکه (۳۰/۴۰/۶۰) درست قبل از هسته خودش با ۶۴ سوکت غربال می‌شود — اولین آزمون واقعی فوری شروع می‌شود. دو تکه موازی روی هم همان سقف ۱۲۸ سوکت قبلی را نگه می‌دارند (امن برای گوشی ۱ گیگی).
- **پله اول (ده‌تای خوش‌سابقه) مشروط شد:** فقط وقتی اجرا می‌شود که حداقل یک سرور تاریخچه واقعی داشته باشد (`probeRuns > 0`). اجرای اول یا بعد از رفرش ساب که آمار صفر است، مستقیم می‌رود سراغ جریان تکه‌ای.
- **وصل فرصت‌طلبانه:** تغییری لازم نبود — با استریم زنده (`onFirstSeen`) اولین سالمِ هر تکه بلافاصله verify/proof و publish می‌شود؛ با حذف جاروی کامل، این وصل اول دیگر پشت ~۴۰ ثانیه معطلی نمی‌ماند.

## [1.0.80] - 2026-09-04

### Fixed — ✅ حکمِ «سالم با لغزشِ اولیه» — دیگر سرورِ خوب حکمِ بد نمی‌گیرد

- **کیسِ 88.198.82.153:** `s2 [example] FAIL timeout` ولی بعدش `example=2/3` و همه‌ی ۳ شبکه پاس شدند، `tail` سریع (`min=136-195ms`) → این «گرم‌شدنِ اولین اتصال/اولین DNS» است، نه DPI. verdict قبلی اشتباه می‌گفت «⚠️ DPI تأخیری».
- **حل:** اگر ۱-۲ FAIL باشد ولی **هر ۳ شبکه حداقل یک بار پاس شوند** و `tail` سریع باشد → `✅ سالم — لغزشِ اولیه که جبران شد`. DPI تأخیریِ واقعی (الگوی تکرارشونده/بدترشونده) همچنان ⚠️ می‌ماند.

## [1.0.79] - 2026-09-04

### Fixed — ⚙️ حکمِ جدید «خطایِ خودِ تست» + ریشه‌ی cache-file

- **باگِ 1.0.78:** `start or reload service: initialize cache-file: timeout` (هسته‌ی probe بالا نیامد) را verdictِ «نصفه-مرده» می‌گرفت و کاربر را به حذفِ سرورِ زنده تشویق می‌کرد — دو بار دیده شد روی `88.198.82.147/148` (زنده).
- **ریشه:** مسیرِ probe-cache به‌خاطرِ escape‌ی اشتباهِ `\${...}` داخل string literal، با نامِ ثابت `probe-cache-${...}.db` ساخته می‌شد — همه‌ی probeها روی **همان یک فایل** قفل می‌شدند؛ وقتی هسته‌ی VPN هم زنده است، فایل‌لاک timeout میدهد.
- **حل:** escape درست شد → هر probe مسیرِ یکتای خودش (`probe-cache-<millis>.db`). + verdictِ جدید `⚙️ خطایِ خودِ تست — هیچ پکتی زده نشد، درباره‌ی سرور نظری نمیدیم؛ دوباره 🧪 بزن` که دیگر هیچ‌وقت حکمِ مرگِ سرور را از خرابیِ تست نمی‌دهد.

## [1.0.78] - 2026-09-04

### Fixed — 🧪 verdict جدید «تونل بالا نیامد» + اشتباهِ سرورهایِ هم‌نام

- **یافته‌ی divine-morning:** اشتراک چند ردیف با **نامِ یکسان** می‌دهد (`trojan 35.241.172.224` مرده و `trojan 88.198.82.147` زنده) — کاربر 🧪 را روی ردیفِ مرده زد و فکر کرد سرورِ زنده مرده‌ست. **همیشه قبل از 🧪، 🔍 بزن و `"server":` را در JSON چک کن.**
- **verdict جدید:** همه‌ی ۱۰ sample timeout → `☠️ تونل اصلاً بالا نیامد — سرور/پورت مرده یا بلاک` (جدای «نصفه-مرده» که یعنی تونل بالا می‌آید ولی وب بسته است). classification تایم‌اوت هم کامل شد (`timed out` هم می‌گیرد).

## [1.0.77] - 2026-09-04

### Fixed — 🧪 3-URL deep test — سرورِ نصفه-مرده رو تضمینی می‌گیره

- **لو رفتنِ tgfree:** تست کردی — با VPN فقط `gstatic` → `204 ✅` ولی `google.com`/`example.com`/`cloudflare` همه `000 ❌` (بدون VPN همه `200 ✅`). یعنی سرورِ `tgfree` فقط probe-URL رو جواب میده و بقیه‌ی وب رو `EOF` می‌کنه — `سرورِ نصفه-مرده`، نه DPI.
- **حل:** `🧪` حالا هر ثانیه یکی از **۳ URL از ۳ شبکه‌ی جدا** رو می‌زنه (چرخشی): `gstatic` (گوگل) + `example.com` (IANA) + `cloudflare/cdn-cgi/trace` (کلودفلر). سروری که فقط یکی رو سفید کرده → `❌ سرورِ نصفه-مرده — این URLها کلا بلاک‌ن: ...` و بندازش دور.
- **verdict جدید:** `✅ سالمِ تضمینی (SOCKS×3URL) — هر ۳ شبکه (گوگل+IANA+کلودفلر) پاس شد` / `❌ سرورِ نصفه-مرده (URLهای مرده لیست میشن)` / throttle و DPI تأخیری هم گزارش میشه. هر sample اسم URLش رو هم نشون میده: `s1 [gstatic]: 383ms`.
- **Auto هنوز سریع:** تستِ سریعِ همه‌ی سرورها همون `gstatic` می‌مونه؛ فقط `🧪` که خودت می‌زنی ۳-URL میشه.

## [1.0.76] - 2026-09-04

### Fixed — 🧪 SOCKS real fetch — تضمینی (DPI فریب urlTest رو لو میده)

- **مشکل:** `🧪 1.0.75` با `urlTest داخلی sing-box` می‌زد → DPI اونو پاس میداد ولی `گوگل واقعی از TUN` رو می‌زد. برای همین `tgfree` شد `10/10 ✅` ولی تو گفتی `حتی گوگل هم باز نمیشه` — همون فریبی که گفتی.
- **حل تضمینی:** `🧪` حالا `SOCKS 127.0.0.1:<port>` واقعی باز می‌کنه و با `OkHttp` درست مثل `Chrome` از همون تونل `GET https://www.gstatic.com/generate_204` می‌زنه. هر چی `DPI` به `VPN واقعی` بزنه به اینم می‌زنه — دیگه گول نمی‌خوریم.
- **نتیجه:** اگه `🧪 10/10 ✅` شد → `VPN` هم گوگل/تلگرام رو باز می‌کنه. اگه `s3 FAIL` شد → همون `فریب پینگ` لو رفت. `fragment` برای `Reality` بی‌اثره (همون که تست کردی).

## [1.0.75] - 2026-09-04

### Added — 🧪 Deep 10s test — real packet sustain (DPI delayed kill)

- **تستِ عمیقِ واقعی:** هر سرور حالا `🧪` داره کنار `🔍`. می‌زنی → تونل `10` ثانیه باز می‌مونه و هر ثانیه `1` پکتِ واقعی می‌فرسته. می‌بینی `ثانیه 7` `DPI` می‌زنه یا نه — همون `هی وصل هی قطع` لو میره. `340ms` فیکِ 1 ثانیه‌ای دیگه فریب نمی‌ده.
- **چی نشون میده:** `10` تا `sample` (`s1: 340ms` ... `s7: FAIL(timeout/RST)`) + `min/max/fails` + `verdict` فارسی: `✅ سالمِ پایدار 10/10` / `⚠️ DPI تأخیری ثانیه 7` / `❌ DPI زد 6/10 FAIL`. همه قابل کپی (`SelectionContainer` + دکمه کپی هر بخش).
- **Fix Reality verdict:** برای `Reality` دیگه `record_fragment=false` رو خطا نمی‌زنه — `SNI` با `public_key` قایم شده و نیازی به fragment نیست. قبلاً اشتباه `SNI لو میره` می‌گفت.
- **بدون حدس:** `tcp fragment` بی‌اثر برای `Reality` (همون که گفتی) — تستِ عمیق با `SNI/pbk/flow/utls` واقعی می‌زنه و تضمینی میگه با چی زنده میشه.

## [1.0.74] - 2026-09-04

### Added — 🔍 Packet Inspector (full DPI analysis per-server)

- **تحلیلِ کاملِ پکت:** هر سرور تو `Profiles` حالا دکمه `🔍` داره. می‌زنی → یه هسته‌ی جدا (`probe-cache-<ts>.db`) همون `outbound` واقعی رو با `ConnectionFlags` می‌سازه و `1` پکتِ کامل (`TLS ClientHello` + `WS Upgrade` + `GET generate_204`) می‌فرسته و برمی‌گردونه.
- **چی نشون میده:** `delay`/`timeout`/`RST`، `SNI`/`utls`/`record_fragment`/`fragment(TCP)`، `transport`، `timeline` دقیق (build → startCore → urlTest → poll)، و `outbound JSON` کامل (برای کپی به Wireshark). `verdict` فارسی میگه: `✅ سالم` / `⚠️ لب مرز` / `❌ DPI زد`.
- **تحلیلِ DPI:** `ProbeCoreRunner.PacketInspection` شامل `record_fragment` (SNI تو تیکه ۲ قایمه یا نه)، `fragment(TCP)` (Aggressive)، `utls`، و توضیح اینکه چرا `پینگِ` 1 ثانیه‌ای دیوونه رو لو نمیده (DPI بعد 15s می‌زنه). پایه برای `deep 5s` و `flap` بعدی آماده‌ست.
- **UI:** `ServerRow` حالا `🔍` + `⚡` داره، دیالوگِ `AlertDialog` با `verdict` + `timeline` + `outbound JSON` + دکمه `بستن`. `ServersViewModel.inspectPacket(id)` با `inspectingIds` اسپینر جدا.

## [1.0.73] - 2026-09-04

### Changed — Single-test globally + Home cleanup (atomic)

- **حذف `⚡` از Home:** کارت Auto-Connect دیگر دکمه تست ندارد — فقط `Switch` می‌ماند. تست دستی فقط از `Profiles` (هر پروفایل یه `⚡`)، سردرگمی دو ورودی حذف شد. متن «Not tested yet» هم به «go to Profiles to test» تغییر کرد.
- **تک‌تستِ سراسری:** هر لحظه فقط **یک** `probeProfileServers` در کل اپ (چه دستی چه اتوماتیک). اگر پروفایل دیگری while probing تست شود → `probeError = "تستی در حال اجراست — اول تست قبلی را لغو کنید"` و `Snackbar` نمایش می‌دهد. دیگر چند هسته موازی و `successRate` الکی خراب نمی‌شود.
- **اولویت اتوماتیک (پادشاه):** اگر تست دستی در حال اجراست و اتوماتیک (سناریو 1/3) تریگر شد → دستی `cancel` می‌شود (150ms grace + `clearAllTesting`) و اتوماتیک می‌رود. دستی نمی‌تواند اتوماتیک را بلوکه کند — مطابق درخواست «اتوماتیک از دستی مهم‌تره».
- **دکمه‌ی لغوِ واحد:** `TopBar` در `Profiles` وقتی `isProbing=true` دکمه `× لغو` نشان می‌دهد که `cancelProbe()` می‌زند — فقط یدونه، نه روی هر کارت. اسپینر فقط روی کارتِ در حال تست می‌چرخد، بقیه `disabled`.
- **پاکسازی:** `HomeScreen` متغیرهای `probingIds/isProbingActive` حذف، `Navigation` هر دو سناریو با `isAuto=true` صدا می‌زند، `ProfilesScreen` دکمه تست با `isAuto=false` و `enabled=!isProbing` شد.

## [1.0.72] - 2026-09-04

### Fixed — Atomic probe + Auto race fixes (43→22 flicker)

- **ریشه ۱ — شمارش 43→22 (flicker):** `Repository.getByProfile` بر اساس `latencyMs ASC` برمی‌گرداند (`-1` اول) → چانک اول همه مرده‌ها، چانک دوم همه زنده‌ها → وسط تست 43 زنده (از چانک اول + داده کهنه) و آخر تست 22 (بعد از بازنویسی چانک دوم). **حل:** `realServers.sortedBy { id }` برای چانک‌بندی پایدار + `db.withTransaction { batch update }` هر چانک یکبار Flow emit می‌کند، بدون فلیکر تیکه‌تیکه.
- **ریشه ۲ — گارد 6 race:** `if (contains) return` قبل از `+profileId` اتمیک نبود — دو تپ همزمان هر دو رد می‌شدند و دو probe موازی روی یک پروفایل می‌رفت. **حل:** `Mutex` اختصاصی `probeGuardMutex` با `withLock` برای check-and-set و `withLock` برای حذف، + `invokeOnCompletion` تمیز.
- **ریشه ۳ — `probeResults` race:** `results.add(0,res)` از `Dispatchers.IO` و `probeResults.value = results.toList()` روی Main بدون lock → لیست همزمان دستکاری می‌شد. **حل:** `synchronized(results)` و کپی اتمیک.
- **اثر روی Auto:** شمارش پایدار + گارد اتمیک → `fastestReachable` وسط تست پرش نمی‌کند و AutoSwap تصمیم اشتباه نمی‌گیرد. برای آینده `successRate` پایه تمیز است.

## [1.0.71] - 2026-09-04

### Changed — Probe mirrors VPN config via ConnectionFlags (future-proof sync)

- **تست دقیقاً مثل وصل می‌شود:** `ProbeCoreRunner` دیگر `enableFragment=false` هاردکد نمی‌کند — حالا `AppSettings.getConnectionFlags(ctx)` را می‌خواند، دقیقاً مثل `ZenVpnService`. یعنی با `Aggressive` خاموش → هر دو `record_fragment=ON + fragment=OFF`، با `Aggressive` روشن → هر دو `fragment=ON`. پینگ تست و وصل از یک خط‌کش.
- **جای باز برای آینده:** `AppSettings.ConnectionFlags(data class)` تنها منبع حقیقت است — فردا `uTLS`/`ECH`/`fragmentSize` اضافه شود فقط همین دیتاکلاس بزرگ می‌شود، هر دو طرف (`VPN` و `Probe`) اتومات هماهنگ می‌مانند، بدون هاردکدِ دوگانه.
- **بی‌اثر برای حالت پیش‌فرض:** چون Aggressive پیش‌فرض خاموش است، برای ساب فعلی (`divine-morning...` با ۱۲۰ سرور `TLS+WS`) هیچ تغییرِ پینگ/سرعتی ندارد — فقط پایه‌ی `successRate` صادق شد.

## [1.0.70] - 2026-09-04

### Fixed — Purge fake-positive probe paths (atomic, successRate-safe)

- **حذف `ServersViewModel.testLatency(fake)`:** تابع `testLatency(server)` که `(50..600).random()` می‌زد و `updateLatency` فیک می‌کرد کامل حذف شد — اگر successRate فردا روی `latency>0` شمرده شود، این مسیر فیک‌پازیتیو را آلوده می‌کرد.
- **حذف `Repository.testLatency(serverId)`:** تابع `parser.testLatency`ِ TCP خام (بدون هندشیک پروتکل) از Repository حذف شد — Reality مرده با پورت باز، پینگ کمِ فیک می‌داد.
- **Deprecated `SubscriptionParser.testLatency/testLatencies`:** هر دو با `@Deprecated(WARNING)` علامت خوردند و داکِ «فقط tunnel-only via ProbeCoreRunner» اضافه شد — کامپایل هشدار می‌دهد و در 1.1.0 حذف می‌شوند. مسیرِ batch داخلی هم دیگر برای Auto استفاده نمی‌شود.
- **نتیجه:** هیچ مسیرِ Auto/SuccessRate دیگر از TCPِ سرد رد نمی‌شود — فقط `ProbeCoreRunner.urlTest("probe-group")` با هندشیک کاملِ پروتکل (VLESS/VMess/Trojan/Reality) → `delay>0` = واقعاً وصل، `delay==0` = فیل. پایه‌ی successRate تمیز شد.

## [1.0.69] - 2026-09-03

### Fixed — Auto truly Smart-Connect (root-cause atomic fix, 3 bugs)

- **ریشه ۱ — Listener گم می‌شد (سناریو ۱ کوره):** `NavigationRoot`‌ لیسنر `SharedPreferences` را داخل `LaunchedEffect(Unit)` با متغیر local ثبت می‌کرد — SharedPreferences فقط `WeakReference` نگه می‌دارد و بعد GC لیسنر پاک می‌شد. نتیجه: تاگل Auto در Home/Settings ذخیره می‌شد اما `NavigationRoot` هرگز تغییر `isAutoEnabled` را نمی‌دید → `prevAuto` برابر مقدار فعلی می‌ماند → سناریو ۱ (`!wasAuto && isAutoEnabled`) هیچ‌وقت trigger نمی‌خورد. **حل:** `DisposableEffect(ctx)` با `onDispose unregister` و ref قوی — دقیقاً مثل `SettingsScreen` که قبلاً درست شده بود.
- **ریشه ۲ — سوییچ واقعی تونل هرگز انجام نمی‌شد:** `probeProfileServers(autoSelectFastest=true)` فقط DB را `clearSelection+selectById` می‌کرد. `serversVm.selectServer()` که Intent سوییچ تونل (`ACTION_SWITCH_SERVER`) را می‌فرستد هرگز صدا زده نمی‌شد. چون DB سرور جدید را انتخاب‌شده علامت می‌زد، `AutoSwap` می‌دید `target.isSelected==true` و skip می‌کرد → تونل تا ابد روی سرور قبلی می‌ماند. **حل:** بلوک DB-select از `ProfilesViewModel` حذف شد — حالا فقط لاگ می‌زند و سوییچ واقعی را به `NavigationRoot`‌‌یِ AutoSwap (reactive `fastestReachable -> serversVm.selectServer(isAuto=true)`) می‌سپارد — همان مسیر تپ دستی، تک منبع حقیقت.
- **ریشه ۳ — صفر شدن پینگ‌ها قبل از probe:** `Repository.testLatenciesForProfileReal` اول کار `resetLatenciesForProfile` می‌زد. اگر probe وسط راه fail می‌شد (اینترنت ضعیف سامانتل)، همه latencyها ۰ می‌شدند → `fastestReachable==null` → AutoSwap کور می‌ماند. **حل:** resetِ upfront حذف شد — هر `updateProbeResult` (حتی ۰ برای dead) تک‌تک جایگزین می‌شود؛ داده کهنه بهتر از داده صفرِ فیک است.

## [1.0.68] - 2026-09-03

### Added — Auto triggers test automatically (scenarios 1-3 + guard 6)
- **سناریو ۱:** VPN روشن + Auto OFF→ON → خودکار ⚡ روی `activeProfile` (همان فلو رعدوبرق، `autoSelectFastest=true`)
- **سناریو ۳:** VPN OFF→ON + Auto ON → خودکار ⚡ روی `activeProfile` هنگام وصل
- **سناریو ۲:** VPN خاموش + Auto OFF→ON → تست نمی‌کند (فقط آماده، طبق درخواست)
- **گارد ۶:** اگر همان پروفایل در حال تست است (`probingProfileIds.contains`) تست دوم استارت نمی‌شود — از race/تست موازی جلوگیری
- پیاده‌سازی در `NavigationRoot` با `prevAuto/prevConnected` و `LaunchedEffect(isAutoEnabled, isConnected, activeProfile.id)` + لاگ `AutoProbe`

## [1.0.67] - 2026-09-03

### Fixed — theme atomic, sort-by-ping, anti-filter, stable numbering
- **تم اتمیک:** `MainActivity` لیسنر `SharedPreferences` با `DisposableEffect` و `unregister` نگه داشته شد — باگ `WeakReference` که `OnSharedPreferenceChangeListener` بعد از GC دیگر صدا نمی‌زد و دکمه‌های Light/Dark/Auto گاهی کار نمی‌کردند حل شد. `SettingsScreen` هم `DisposableEffect` برای همگام‌سازی از هر تب.
- **سورت بر اساس پینگ:** `ProfilesScreen` وقتی سورت خاموش بود باز هم بر اساس `latencyMs` سورت می‌کرد (هر دو شاخه `compareBy latency`). الان خاموش = `sortedBy id` (ترتیب اصلی)، روشن = `latency ASC` با dead آخر. `sortByPingEnabled` هم با `DisposableEffect` ری‌اکتیو شد تا تغییر در Settings فوراً Profiles/Servers را ری‌کامپوز کند.
- **Anti-Filter جا نشدن متن:** `SettingsScreen` حالا `verticalScroll` دارد و کارت Anti-Filter `Alignment.Top` + `spacedBy(4.dp)` — توضیح طولانی `Aggressive mode` کامل wrapping می‌شود.
- **شماره ثابت سرور مثل کارینگ:** هر پروفایل سرورهایش بر اساس `id ASC` شماره ۱..N می‌گیرند (`idToStableNumber`) و شماره به‌صورت badge دایره‌ای جدا از نام (نه چسبیده به `name`) قبل از اسم نمایش داده می‌شود. با پینگ/سورت جابه‌جا نمی‌شود؛ حتی اگر سرور ۱۸ با ۵۰۰ms بالای لیست بیاید شماره‌اش ۱۸ می‌ماند.

## [1.0.63] - 2026-09-03

### Fixed — Auto ON while VPN already connected now triggers

- `LaunchedEffect` فقط با `fastest`/`isConnected` بیدار می‌شد، با `Auto ON` بیدار نمی‌شد. الان `isAutoEnabled` هم کلیدِ افکت است.
- `selectServer(isAuto)` — دستی `Auto OFF` می‌کند، ولی سوییچِ خودِ `Auto` روشن می‌ماند.

## [1.0.62] - 2026-09-03

### Changed — manual disables Auto, remove 15s, auto keeps clean switching

- دستی `Use` زدن الان `Auto OFF` می‌کند (تا خودت دوباره `ON` نکنی). اون `15s` کلا حذف شد.
- `Auto ON` هر بار `fastestReachable` از تست بهتر شد (حداقل 30ms بهتر) تمیز `stop→start` می‌کند تا آخر، با `Switching` + `3s` cooldown تا وسط سوییچ قاطی نشود.

## [1.0.61] - 2026-09-03

### Fixed — auto vs manual race

- دستی درست شده بود ولی `Auto` وسطِ `stop→start` دوباره `selectServer` می‌زد و `switchJob` کنسل می‌شد. الان `VpnState.Switching` اضافه شد و سوییچ تا 3s بعدش `Auto` را بلاک می‌کند + `15s` دستی هم همچنان.

## [1.0.60] - 2026-09-03

### Fixed — switch disconnects but never reconnects

- `switchServer` قبلاً `stopVpn()` صدا می‌زد که `stopSelf()` می‌کند و سرویس قبل از `startVpn` می‌مرد → قطع می‌شد ولی برنمی‌گشت. الان فقط engine را `stop()` می‌کند (سرویس زنده می‌ماند) + `lastStartMs` ریست می‌شود تا debounce 800ms سوییچ سریع را نخورد.

## [1.0.59] - 2026-09-03

### Fixed — cache-file timeout + stuck TUN (force-stop needed)

- `cache-file: timeout` برگشت چون کانفیگ اصلی `experimental.cache_file` نداشت و `stop→200ms→start` هنوز قفل فایل را نگه می‌داشت. الان `experimental.cache_file {enabled:false, path=vpn-cache-<ts>.db}` ایزوله مثل probe + `clash_api 127.0.0.1:0`.
- `وقتی وصل میشه قطع نمیشه / وقتی قطع شد وصل نمیشه` — `switchServer` فقط `200ms` می‌خوابید و `Already running` می‌خورد. الان تا `isRunning()==false` تا 1.5s صبر می‌کنه و اگر نشد force `stop()`.

## [1.0.58] - 2026-09-03

### Fixed — restart actually restarts (Already running)

- `vpnJob.isActive` اشتباه بود (one-shot launch بعد از start تمام می‌شه) → سوییچ می‌رفت شاخه `when not connected` و بدون `stop` مستقیم `start` می‌زد → `Already running` و هیچ ری‌استارتی نمی‌شد. الان همیشه `stop → 200ms → start` با `wasRunning` از `isRunning()` واقعی.

## [1.0.57] - 2026-09-03

### Fixed — switch when disconnected + empty name log

- `SWITCH ignored` حذف شد — اگر VPN خاموش/Failed باشه و سرور عوض کنی، الان مستقیم `startVpn(newServer)` می‌زنه (قبلاً ignore می‌کرد و هیچی نمی‌شد).
- لاگ سوییچ الان `host:port` و `state` هم نشون می‌ده تا دیباگ `pool=0` با اسم خالی راحت باشه.

## [1.0.56] - 2026-09-03

### Changed — remove fingerprint sanitizer, one bad = one fail

- sanitizer برداشته شد — با تک outbound دیگه لازم نیست. `fp=unsafe` فقط همون یه سرور رو Fail می‌کنه (checkConfig همون تک outbound)، نه نود نه pool.

## [1.0.55] - 2026-09-03

### Changed — faster switch (150ms blink)

- چشمک از 700ms به 150ms کم شد — سوئیچِ تمیز هنوز قطع/وصلِ کامل ولی حسِ hot-swapِ سریع.

## [1.0.54] - 2026-09-03

### Changed — hot-swap removed, clean disconnect/reconnect

- **درخواست کاربر:** موقع عوض کردن سرور، VPN باید یکبار قطع و وصلِ تمیز بشود تا اعمال بشود (نوتیفیکیشن هم اسمِ جدید را نشان دهد). hot-swapِ زنده با `selectOutbound` روی این libbox قابل اعتماد نبود (لاگ 07:32: default نادیده گرفته شد).
- **حل:** `ACTION_SWITCH_SERVER` حالا `stopVpn() → delay 700 → startVpn(newServer)` با **تک outbound** و بدون selector pool انجام می‌دهد — یک نودِ خراب هیچ‌وقت نودِ دیگر حتی هم IP را خراب نمی‌کند. pool موقت ۱۲۰/۳۰۰ تایی حذف شد، کانفیگ از ۱۳۷KB به ~4KB سبک شد.

## [1.0.53] - 2026-09-03

### Changed — all 122 nodes selectable, dead↔healthy hot-swap works both ways

- **درخواست:** همه سرورها حتی `127.0.0.1` فیک و مرده‌ها قابل انتخاب باشند — `Use` دیگر غیرفعال نیست، `active` روی هر انتخابی می‌نشیند.
- **حالت ۱:** مرده انتخاب → VPN روشن → تلگرام وصل نمیشه (درست، چون default مرده اولِ pool است). حالا همون حین VPN روشن، سالم بزنی → hot-swap via `selectOutbound` به سالم و تلگرام وصل میشه.
- **حالت ۲:** سالم انتخاب → VPN روشن → تلگرام وصله. حالا مرده بزنی → hot-swap به مرده و با `interrupt_exist_connections: true` کانکشن‌های قبلی قطع و اتصال جدید از طریق مرده فیل میشه → تلگرام قطع میشه (قبلاً به خاطر guard `isFakeInfo` اصلاً سوئیچ نمی‌کرد).

## [1.0.52] - 2026-09-03

### Changed — all servers kept, one bad never breaks the pool

- **درخواست کاربر:** حتی سرور مرده هم حذف نشود — همه ۱۲۲ نود (شامل ۲ تا `127.0.0.1` حجم/تاریخ) در DB و لیست می‌مانند. `Use` روی فیک غیرفعال و با badge "اطلاعاتی" است، ولی حذف نمی‌شود.
- **ایزوله:** پارسر دیگر فیلتر نمی‌کند؛ فیک‌ها از pool (selector) کنار گذاشته می‌شوند نه از DB — پس حتی اگر `fp=unsafe` یا `127.0.0.1:1080` باشد، نه pool می‌سوزد نه مرده روی سالمِ همون IP اثر می‌گذارد. ساخت pool هم per-outbound `try/catch` دارد — یک outbound خراب فقط خودش skip می‌شود، ۲۷۸ تای دیگر سر جایشان می‌مانند.

## [1.0.51] - 2026-09-03

### Fixed — selector default ignored, traffic went via wrong outbound

- **ریشه لاگ 07:32:** انتخاب `🇩🇪 TROJAN 88.198.82.148:80` با `default=s7ab975f9` ولی ترافیک واقعی رفت روی `vless[s29a460ce]` — یعنی selector مقدار `default` را نادیده گرفته و به اولین عضو رفته بود.
- **حل:** `launchedTag` حالا همیشه اولِ `memberTags` قرار می‌گیرد و `default` بدون شرط روی همان ست می‌شود — حتی اگر sing-box به هر دلیل `default` را نخواند، اولین outbound همان سرورِ انتخابیِ کاربر است.

## [1.0.50] - 2026-09-03

### Fixed — checkConfig crash on unknown uTLS fingerprint "unsafe"

- **ریشه:** ساب مقدار `fp=unsafe` داشت (منظورش insecure بوده نه fingerprint) — sing-box 1.14.0 آن را به عنوان uTLS fingerprint می‌خواند و کل کانفیگ pool با `unknown uTLS fingerprint: unsafe` در `outbound[99]` فِیل می‌شد → با وجود selector pool ۲۷۹ عضوی، کل VPN استارت نمی‌شد (حتی اگر سرور انتخابی خودش سالم بود).
- **حل:** fingerprint حالا sanitize می‌شود — فقط `chrome/firefox/safari/ios/android/edge/360/qq/random` پذیرفته، بقیه با warning به `android` (غیر-Reality) یا `chrome` (Reality) fallback می‌کند.

## [1.0.49] - 2026-09-03

### Fixed — ROOT: server selection was picking wrong node (3 bugs)

- **۱) stableTag ناقص (دوباره ریشه‌ای):** فقط ۸ فیلد تو هش بود — دو سرور با هاست/پورت/uuid یکسان ولی path/sni/flow متفاوت، tag یکسان می‌گرفتن → dedupe یکی رو حذف می‌کرد → انتخاب دومی در واقع اولی رو hot-swap می‌کرد. **حل:** stableTag/dedupeKey به ۲۴ فیلد کامل شد (method, headerType, hostHeader, path, tls, alpn, fingerprint, publicKey, shortId, flow, alterId, security, obfs, congestionControl, udpRelayMode و ...).
- **۲) targetInPool با ۳ فیلد اشتباه:** `address+port+protocol` چک می‌کرد ولی stableTag با ۲۴ فیلد — سروری با path متفاوت "در pool" فرض می‌شد در حالی که tagش اصلاً تو selector نبود. **حل:** هر دو مسیر (ServersViewModel و HomeScreen) حالا `stableTag(it) == stableTag(target)` چک می‌کنن.
- **۳) Auto دستی رو بازنویسی می‌کرد + race سوییچ:** کاربر روی یک 🇩🇪 می‌زد، ۷۰۰ms بعد Auto سریع‌ترین 🇩🇪 دیگه رو (IP متفاوت، اسم ظاهری یکسان) انتخاب می‌کرد → به نظر "اشتباه انتخاب شد". همزمان دو `selectOutbound` موازی race داشتن. **حل:** `lastManualSelectMs` + cooldown ۱۵ ثانیه — تا ۱۵s بعد از tap دستی، Auto suppress می‌شه (لاگ `Auto suppressed`). سوییچ‌های موازی با `switchJob.cancel()` سریال شدن — آخرین tap برنده‌ست.

## [1.0.48] - 2026-09-03

### Fixed — selection layer vs name filtering

- `ServerFilter.isFakeInfo` نرم شد: فقط هاست‌های غیرقابل اتصال `127.x/0.0.0.0/::1` هاردبلاک — اسم‌هایی مثل Expire/حجم فقط برای سورت، نه برای بلوکه. ریشه باگ لایه انتخاب بود نه اسم.

## [1.0.47] - 2026-09-02

### Fixed — Auto ON + VPN connected: test result now applies instantly
- **ریشه**: وقتی Auto روشن و VPN وصل بود، `effectiveServer` فقط لحظه Connect انتخاب می‌شد. بعد از تست جدید (۳۰/۱۲۲ یا ۲۰۰۰ نود) سریع‌ترین سرور در DB عوض می‌شد ولی تونلِ زنده هنوز روی سرور قبلی می‌ماند → کاربر مجبور بود خاموش/روشن کند.
- **حل**: `HomeScreen` حالا وقتی `Auto=ON` و `VPN=Connected` است، تغییرِ `fastestReachable` را با ۱.۲ ثانیه debounce رصد می‌کند و خودکار `switchServerIntent` با pool جدید می‌فرستد — سوییچ زنده via `selectOutbound` بدون قطع TUN. اگر هدف در pool نباشد یا سوییچ ممکن نباشد، چیزی نمی‌شود و دفعه بعد retry می‌کند.

## [1.0.46] - 2026-09-02

### Fixed — Hot-swap used order-dependent tags, IP never changed
- **ریشه**: تگ‌های selector به شکل `s0..sN` بر اساس ترتیب مرتب‌سازی ساخته می‌شدند. لیست هنگام اتصال و هنگام سوییچ با latencyهای متفاوت دوباره sort می‌شد → تگِ مقصد در کانفیگِ در حال اجرا با تگِ محاسبه‌شده در intent متفاوت بود، در نتیجه `selectOutbound("proxy","s1")` سرور اشتباهی (یا همون قبلی) رو انتخاب می‌کرد و IP عوض نمی‌شد.
- **حل**: تگ‌ها حالا پایدار و مستقل از ترتیب‌اند: `stableTag = "s" + hash(protocol:address:port:uuid:password:network:sni:publicKey)` — ترتیب pool هرچه باشد، تگِ یک سرور همیشه یکی است؛ هم در `generateConfig` و هم در `switchServer`.

## [1.0.45] - 2026-09-02

### Added — Hot-swap (Karing-style server switching)
- **تغییر سرور بدون قطع شدن VPN**: انتخاب سرور در تب Servers وقتی VPN روشنه، تونل رو زنده سوییچ می‌کنه (selector group + `selectOutbound` از طریق libbox CommandClient) — دیگه لازم نیست خاموش/روشن کنی
- کانفیگ اصلی حالا یک `selector` گروپ با تا **۱۰۰ سرور** می‌سازه (مرتب بر اساس پینگ) — مسیر/DNS بدون تغییر روی tag `proxy` می‌مونه
- اکشن جدید `SWITCH_SERVER` در `ZenVpnService` — اگر سوییچ ممکن نباشه، خودکار به قطع/وصل کامل fallback می‌کنه
- نمایش وضعیت سوییچ با پیام فارسی «سرور عوض شد: …» در تب Servers
- `interrupt_exist_connections: true` — کانکشن‌های قدیمی روی سرور قبلی فوراً به سمت سرور جدید هدایت می‌شن

### Changed — Test works with VPN ON (guard lifted)
- **تست سرورها با VPN روشن هم انجام می‌شه** — گارد قبلی حذف شد. دلیل: ترافیک خود اپ از TUN مستثنیه (`addDisallowedApplication(packageName)`) و کش probe هم ایزوله‌ست (`probe-cache-<ts>.db`)، پس نتیجه تست در هر دو حالت یکسانه
- حذف مسیر dead-code tunnel-probe (LatencyProbeService probeAll/CoreAccess/Repository testAllLatenciesReal + fallback) — ~۳۰۰ خط پاک‌سازی
- فیکس: `Libbox.setup` در LibboxRunner حالا «already set up» رو تحمل می‌کنه (قبلاً اگر probe اول setup می‌کرد، بعدش start VPN کرش می‌کرد)

## [1.0.44] - 2026-09-02

### Fixed — UI polish (user report)
- **پیام VPN روشن**: حذف پیشوند انگلیسی `VPN` که باعث باگ bidi و نمایش `(روش` می‌شد — حالا `برای تست دقیق، VPN را خاموش کنید...`
- **Delete دوخطی**: دکمه‌های ProfileCard از `Row` به `FlowRow` تغییر کرد — در صفحه‌های کوچک Delete دیگر به `Dele/te` نمی‌شکند.

## [1.0.43] - 2026-09-02

### Fixed — Navigation (user report)
- **View Servers → Home کار نمی‌کرد**: دکمه‌های HomeScreen حالا از `navigateToTab` (popUpTo+saveState+restoreState) استفاده می‌کنن مثل BottomBar — قبلاً `navigate()` ساده بود و stack رو به‌هم می‌ریخت، برگشت با Home ممکن نبود و باید Back می‌زدی.
- **Manage Profiles اشتباه می‌رفت Servers**: وقتی پروفایلی فعال نیست دکمه `Manage Profiles` به‌جای `Servers` حالا درست میره `Profiles`.

## [1.0.42] - 2026-09-02

### Fixed — Probe vs VPN contention (user report)
- **VPN روشن + Test → cache-file timeout**: probe حالا `probe-cache-<ts>.db` جدا + `store_fakeip=false` + `clash_api 127.0.0.1:0` جدا استفاده می‌کنه — حتی با `enabled=false` هم sing-box به `workingPath` دست می‌زد و با قفل VPN تداخل داشت.
- **Test حین اجرا + VPN روشن شدن**: اگر VPN وسط تست روشن بشه، تست خودکار cancel میشه و پیام فارسی `تست متوقف شد — VPN روشن شد` نشون داده میشه به‌جای `cache-file timeout`.
- **دکمه Test وقتی VPN روشنه**: الان به‌جای timeout، پیام `VPN روشن است — برای تست دقیق، VPN را خاموش کنید` میده و probe اصلا شروع نمیشه.
- چک‌لیست بازبینی کد (race/deadlock, error handling, security, perf, edge, architecture) به حافظه اضافه شد.

## [1.0.41] - 2026-09-02

### Fixed — Race conditions audit (18 fixes)
- **VPN connect/disconnect race (RC-01/02)**: `ZenVpnService` now uses `synchronized(vpnLock)` + `@Volatile lastStartMs` with 800ms debounce and `teardownScope` (separate from `serviceScope`) so `stopVpn` cleanup survives `onDestroy` cancellation. Fixes rapid tap "qati/shansi" and `onRevoke` drift.
- **SingBoxManager thread-safety (RC-03)**: `state` and `runner` are now `@Volatile` with `runnerLock` synchronized start/stop — prevents double-start overwriting TUN fd.
- **Probe job leak (RC-04/08)**: `ProfilesViewModel` now tracks per-profile jobs in `ConcurrentHashMap` with `probeMutex`, `ProbeScope.cancelAll()` and proper `onCleared()` — concurrent ⚡ on two profiles no longer loses a job reference.
- **Atomic server selection (RC-05)**: `ServersViewModel.selectServer()` and auto-select fastest now use `db.withTransaction { clearSelection(); selectById() }` — rapid taps on two servers can't leave 0 or wrong selection.
- **Subscription sync race (RC-06/07)**: `Repository.syncSubscription` now serializes per-profile with `Mutex` map + `Room.withTransaction` (proper `androidx.room.withTransaction`) instead of raw `beginTransaction` that could interleave threads or deadlock SQLite.
- **Probe core global setup (RC-09)**: `ProbeCoreRunner.libboxSetupDone` moved to `companion object` with global `libboxSetupLock` — two concurrent probes no longer race `Libbox.setup`.
- **Probe cancellation & threading (RC-10/13)**: `probeChunk` poll loop now uses `delay()` + `ensureActive()` instead of `Thread.sleep` blocking `Dispatchers.IO` pool; cancel is respected within 400ms instead of 12s. 2277-node profile no longer hangs.
- **VpnViewModel debounce (RC-11)**: `lastActionMs` is now `@Volatile` — rapid clicks from different threads correctly debounced.
- **Log file corruption (RC-12)**: `LogCollector` file rotation now synchronized on `fileLock` — concurrent logs near 500KB threshold no longer interleave `writeText`/`appendText` and corrupt `zenmax.log`.
- **DB singleton (RC-16)**: `ZenMaxApplication.database` now delegates to `AppDatabase.getInstance()` instead of building a second `Room.databaseBuilder` — prevents two SQLite handles on same file.
- **Navigation state (RC-14)**: Bottom nav `saveState/restoreState = true` + `VpnViewModel` app-scoped `StateFlow` keeps VPN state across tab switches.

## [1.0.40] - 2026-09-02

### Fixed — ROOT CAUSE (low-ping ghosts + 2278 nodes)
- **همه سرورها تست میشن، نه فقط 100 تا**: `ProbeCoreRunner` حالا همه 2278 سرور را chunked به 60تایی تست میکنه (قبلاً `.take(100)` بقیه را بیصدا skip میکرد). هر chunk هسته خودش را میسازه و نتایج را بلافاصله ذخیره میکنه.
- **bulk isTesting فیکس**: قبلاً همه 2278 سرور یکجا `isTesting=1` میشدن ولی فقط 100 تا واقعاً تست میشدن → 2178 تا برای همیشه میچرخید. حالا per-chunk `setTesting` + `clearTesting` — فقط chunk فعال میچرخه.
- **تست موازی (×8)**: داخل هر chunk ۸ تا `urlTest` همزمان اجرا میشه با `delayMap` (ConcurrentHashMap). قبلاً سریالی (100ms polling per server) → 100 سرور = 13 دقیقه؛ حالا 60 سرور ≈ 1 دقیقه.
- **DNS برای probe**: کانفیگ probe یک `dns: { servers: [{type: local}] }` + `route.default_domain_resolver` اضافه شد تا `urlTest` بتونه `gstatic generate_204` را resolve کنه.
- **ریشه "پینگ پایین ولی وصل نمیشه"**: سرورهای Reality/VLESS با UUID اشتباه یا کلید خراب، TCP/TLS را پاس میکنن ولی handshake پروتکلی را نه. تست سرد TCP مثبت کاذب میداد. حالا `ProbeCoreRunner.urlTest` هندشیک کامل VLESS را از داخل پراکسی چک میکنه — سرور مرده delay=0 (قرمز/timeout) میگیره و اتوکانکت هرگز انتخابش نمیکنه.

## [1.0.39] - 2026-09-02

### Added
- **REAL protocol-level probe (Karing-style)** — `ProbeCoreRunner`:
  - Boots a temporary sing-box core (no TUN, no VPN permission) with one outbound per server.
  - Issues real `urlTest()` calls — full protocol handshake (VLESS/VMess/Trojan/SS/HY2/TUIC/Reality) through the proxy.
  - Servers with dead protocol / invalid UUID / DPI block get **NO delay** — auto-connect can never pick them.
  - Exact same outbound serialization as the VPN path (`SingBoxManager.buildOutbound`) via `buildOutboundPublic`.
  - `ProbePlatformStub` — bare PlatformInterface for the probe core (no TUN touch).
  - Cold TCP probe remains as fallback if the probe core fails to start.

## [1.0.38] - 2026-09-01

### Fixed
- **Probe killed on navigation**: Navigating from Profiles → Servers cancelled `viewModelScope`, killing the running probe. Fix: probe runs on `ProbeScope` (Application-scoped `CoroutineScope`) that survives ViewModel clearing / navigation.

## [1.0.37] - 2026-09-01

### Fixed
- **ROOT FIX — DNS timeout** + per-batch testing state:
  - `InetSocketAddress(host, port)` does `InetAddress.getByName()` which blocks indefinitely with NO timeout. If DNS is slow/unreachable, Thread hangs forever → server spinner never stops. Fix: DNS resolution via `Thread + Thread.join(timeout)` — **guaranteed** to return.
  - `setTesting(allIds)` marked ALL servers `isTesting=1` upfront, but probe processes in batches of 20 → servers in later batches spun for 30+ seconds. Fix: **per-batch** `setTesting` — only current batch shows spinner.
  - All TCP/TLS timeouts halved (`timeoutMs/2`) to leave room for DNS within total per-server budget.
  - Safety net: `clearAllTesting()` in `finally` catches any orphaned `isTesting=1`.

## [1.0.36] - 2026-09-01

### Fixed
- **ROOT FIX stuck probe v2** — batch-Thread probing with `ConcurrentLinkedQueue` + `Thread.join(deadline)`. All blocking I/O on raw Java Threads, zero coroutine blocking. Disabled profile servers hidden from Servers screen via `observeAllEnabled()` JOIN query.

## [1.0.35] - 2026-09-01

### Fixed
- Stuck probe (attempt): `async` + `withTimeoutOrNull` + `socket.close()`. Root cause was `CoroutineScope(Dispatchers.IO).async` being unstructured — cancellation not propagated.

## [1.0.34] - 2026-09-01

### Added
- Profile enable/disable switch. Disabled profiles' servers hidden from Auto-connect and Servers screen.

## [1.0.33] - 2026-09-01

### Fixed
- False `0`/timeout for Reality/insecure servers: trust-all TLS + fallback TCP latency.
- HY2/TUIC UDP probe via `DatagramSocket.connect`.

## [1.0.32] - 2026-09-01

### Fixed
- `latencyLabel(0)` was "testing…" (green) → dead servers appeared healthy. Changed to "timeout" (red).

## [1.0.31] - 2026-09-01

### Added
- Sort by ping toggle in Servers screen (persisted via SharedPreferences).

## [1.0.30] - 2026-09-01

### Fixed
- Probe speed: timeout 3s, concurrency 20, reset results before each test.

## [1.0.29] - 2026-09-01

### Fixed
- Per-server refresh button removed; spinner for isTesting state.

## [1.0.28] - 2026-09-01

### Added
- Auto-Connect (⚡ Auto virtual server) selects fastest reachable server.
- ⚡ per-profile bulk latency test button.
- Build number shown consistently in Logs/Settings/Home.

### Fixed
- `versionCode`/`versionName` synced with CHANGELOG.

## [1.0.27] - 2026-09-01

### Added
- Real latency probe via `libbox CommandClient.urlTest` when VPN running, TCP ping fallback when stopped.

## [1.0.26] - 2026-09-01

### Fixed
- Base64 decoder: `URL_SAFE` flag silently skips `+`/`/` → only 34/122 servers. Now detects alphabet and tries 6 decode modes.

## [1.0.25] - 2026-09-01

### Fixed
- Binary server names: nodes with `&`/`{`/`}` or 16+ char strings without spaces detected as binary → fallback to `host:port`.
