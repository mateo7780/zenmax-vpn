# عملیات — بیلد، انتشار، دیپلوی، دیباگ

> همهٔ دستورهایی که برای کار با این پروژه لازم می‌شود + تله‌های محیط.

## ۰) پیش‌نیازهای واقعی این ماشین

- **روی این ماشین Android SDK/JDK نیست** → بیلد APK فقط در CI انجام می‌شود (push به `main` → GitHub Actions).
- پوشهٔ کاری گیت: `C:\Users\Admin\zenmax-vpn\src` (**ریشهٔ مخزن همین است، نه پوشهٔ والد**).
- `npm/npx` + دسترسی شبکه برای wrangler (دیپلوی ورکر) موجود است.

## ۱) چرخهٔ انتشار اپ

```powershell
cd C:\Users\Admin\zenmax-vpn\src
git add <files>
git commit -F "C:\Users\Admin\AppData\Local\Temp\opencode\commitmsg.txt"   # پیام چندخطی → فایل، نه -m
git push "https://<TOKEN>@github.com/mateo7780/zenmax-vpn.git" main
```

- CI («Build APK») روی هر push اجرا می‌شود → خروجی مستقیم می‌رود به rolling release با تگ **`latest`**:
  - `app-arm64-v8a-release.apk` (نصب روی گوشی)
  - `app-armeabi-v7a-release.apk`
  - `zenmax-vpn-src.zip` (سورس همان کامیت)
- لینک نصب: <https://github.com/mateo7780/zenmax-vpn/releases/download/latest/app-arm64-v8a-release.apk>
- چک وضعیت آخرین run (با retry؛ `api.github.com` گاهی تایم‌اوت می‌دهد):

```powershell
curl.exe -s -H "Authorization: Bearer <TOKEN>" "https://api.github.com/repos/mateo7780/zenmax-vpn/actions/runs?per_page=3"
```

> ⚠️ توکن داخل هیچ فایلی ذخیره نشود. (توکن‌های قبلی که در چت لو رفتند باید باطل شوند.)

## ۲) دیپلوی ورکر

```powershell
cd C:\Users\Admin\zenmax-vpn\src\worker
$env:CLOUDFLARE_API_TOKEN="<token با اسکوپ Workers>"
$env:CLOUDFLARE_ACCOUNT_ID="<account id>"
npx -y wrangler@4 deploy          # نسخهٔ جدید ثبت می‌شود (UUID در خروجی)
npx -y wrangler@4 rollback <version>   # برگشت به نسخهٔ قبلی در صورت خرابی
```

- تست سلامت بعد از دیپلوی: `https://zenmax-config.alineysan-naha.workers.dev/health`
- **دامنهٔ سفارشی:** توکن فعلی فقط Workers است و نمی‌تواند دامنه بسازد (`POST /accounts/.../workers/domains` → خطای 10405). دو راه:
  1. **داشبورد (ساده‌ترین):** Workers & Pages → `zenmax-config` → Settings → Domains & Routes → Add → Custom domain → مثلاً `api.nastuh.link` (دامنه باید در همان اکانت باشد).
  2. توکن جدید با Zone Read + Zone DNS Edit + Workers Routes Edit.
- `nastuh.link` قبلاً روی کلادفلیر است (NS: `finley.ns.cloudflare.com` / `ollie.ns.cloudflare.com`)، پس افزودن زیردامنه ساده است.
- تست دامنهٔ جدید از این ماشین (بدون تغییر DNS محلی):

```powershell
curl.exe -s -o NUL -w "%{http_code}" --resolve api.nastuh.link:443:104.21.54.6 "https://api.nastuh.link/health"
```

## ۳) کوئری روی D1 (وقتی لازم شد)

```
POST https://api.cloudflare.com/client/v4/accounts/<ACCOUNT_ID>/d1/database/<DB_ID>/query
Authorization: Bearer <TOKEN>
Content-Type: application/json

{"sql": "SELECT operator, verdict, COUNT(*) c FROM config_health GROUP BY 1,2 ORDER BY c DESC LIMIT 20"}
```

- DB ID را از داشبورد → Workers & Pages → D1 می‌گیری (مثل هر رازی، **در ریپو نگذار**).

## ۴) دیباگ — خطوط کلیدی لاگ اپ

لاگ‌ها را از خود اپ (صفحهٔ لاگ‌ها) خروجی بگیر: `zenmax-logs-YYYY-MM-DD_HH-MM.txt`

| خط | معنی |
|---|---|
| `VPN CONNECTED: ...` | اتصال سالم |
| `hidden delivery inbound on 127.0.0.1:<port>` | کانال مخفی در کانفیگ ساخته شد |
| `hidden delivery READY — app fetches may use 127.0.0.1:<port>` | آمادهٔ استفاده (بعد از اتصال) |
| `start failed WITH hidden-proxy inbound ... retrying without it` | لسنر مشکلی داشت؛ VPN سالم ادامه داد (این حالت را گزارش کن) |
| `hidden delivery OFF (tunnel down)` | مسیر مخفی بسته شد |
| `list delivered INSIDE the tunnel (direct path is blocked)` | **لیست از داخل تونل آمد** ← هدف فاز تحویل مخفی |
| `hidden fetch failed too: ...` | حتی از تونل هم نشد (سرور خروجی مشکل دارد؟) |
| `hintTry=ok\|fail\|skip net=...` | تلاش hint (فقط مستقیم) |
| `hint fetch failed: ...` / `hint http <code>` | خطای hint |
| `egressNet=... egressAgeS=... egressOk=... thisNet=... lastTryS=... lastTryOk=... tunnelProxy=...` | تشخیص‌های اپراتور |

## ۵) چک‌لیست تست دستگاه (روی نت ایرانسل / هات‌اسپات)

1. نصب APK جدید (arm64) روی Xiaomi 22041219PG (Android 14).
2. **قبل از اتصال:** صفحهٔ اصلی → باید اپراتور درست را نشان دهد (روی وای‌فای خانه: egress → `rightel`؛ روی داده‌ی ایرانسل: `mtn`).
3. **وصل شو** (با هر کانفیگ موجود) → در لاگ باید `hidden delivery READY` ببینی.
4. **«دریافت سرورها»** بزن → انتظار: لیست می‌آید؛ در لاگ `list delivered INSIDE the tunnel`.
5. تست اپراتور روی هات‌اسپات ایرانسل: انتظار `mtn` + `AS44244` (اگر hint مستقیم بست بود، برچسب از حافظه/عمومی می‌ماند — فاز بعدی).
6. اگر چیزی خطا داد: لاگ تازه را بفرست (از خود اپ خروجی بگیر).

Setup مرجع کاربر (برای دیباگ):
- دو سیم‌کارت: sub2 = Samantel (`43201`)، sub1 = MCI (`43211`، SPN = `IR-MCI`).
- وای‌فای خانه: egress از RighTel (`AS57218`) → برچسب `rightel` درست است.
- هات‌اسپات ایرانسل: از گوشی دوم → باید `mtn`/`AS44244` تشخیص داده شود.

## ۶) تله‌های محیط (درس‌گرفته)

- PowerShell: `Invoke-WebRequest` نیاز به `-UseBasicParsing` دارد؛ `curl.exe` مطمئن‌تر است.
- `git commit -m` با متن چندخطی در PowerShell می‌شکند → همیشه `-F file`.
- خروجی stderr گیت باعث «کد خروج غیرصفر» نمایشی می‌شود حتی وقتی push موفق است → کد خروج واقعی را چک کن.
- `api.github.com` گاهی تایم‌اوت گذرا می‌دهد → حلقهٔ retry.
- `h` در PowerShell alias دستور `Get-History` است؛ برای متغیر استفاده نکن.
- هشدار LF→CRLF گیت روی فایل‌های جدید طبیعی است.

## ۷) امنیت و رازها

- **هیچ توکن/رمز/D1 ID داخل ریپو و مستندات نمی‌آید.** (توکن ادمین ورکر جدا و بیرون از ریپو نگه داشته می‌شود.)
- توکن‌هایی که در چت لو رفتند (GitHub PAT و Cloudflare API) **باید باطل شوند**؛ جایگزین‌ها با حداقل دسترسی ساخته شوند.
- برای ورکر: توکن Workers-scoped کافی است؛ توکن Zone فقط اگر واقعاً نیاز شد.
- هر تغییر جدید را با چک‌لیست `CLOUDFLARE-POLICY-FA.md` بسنج (خصوصاً: هیچ ترافیک VPN از کلادفلیر رد نشود).

## ۸) ساختار CI (برای مرجع)

`.github/workflows/build.yml` → نام: **Build APK**
مراحل: checkout → JDK 17 → Android SDK → cache/download `libbox.aar 1.14.0` → keystore (یا debug fallback) → `assembleRelease` → انتشار دارایی‌ها روی release تگ `latest` (+ پاک‌کردن دارایی‌های اضافه + بررسی اندازهٔ آپلودها).
