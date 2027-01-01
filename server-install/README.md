# ZenVeil server install

نصب سرور ZenVeil روی Ubuntu (x86_64) با یک دستور.

روی کانتینر (root هستی، sudo و systemd نداری):

```sh
curl -fsSL https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install/install.sh | sh
```

روی سرور معمولی با sudo:

```sh
curl -fsSL https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install/install.sh | sudo sh
```

پورت پیش‌فرض `26769` (UDP+TCP) و آدرس پیش‌فرض `cz-prg03.altare.global` است. پورت و آدرس دیگر:

```sh
curl -fsSL https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install/install.sh | sh -s -- 26769 cz-prg03.altare.global
```

## بدون systemd / داخل کانتینر

اگر systemd در حال اجرا نباشد (مثل بیشتر کانتینرها)، اسکریپت سرور را مستقیم با `nohup` در پس‌زمینه اجرا می‌کند؛ لاگ در `/var/log/zenveil.log` و pid در `/run/zenveil.pid` است. توقف:

```sh
kill $(cat /run/zenveil.pid)
```

توجه: با ری‌استارت کانتینر، سرور خودکار بالا نمی‌آید؛ دستور نصب را دوباره اجرا کن (کلیدها از `/etc/zenveil/server.conf` خوانده می‌شوند و عوض نمی‌شوند).

## TUN یا echo

اسکریپت اول TUN و NAT را امتحان می‌کند. اگر محیط اجازه ندهد (نبود `/dev/net/tun` یا `CAP_NET_ADMIN`، که در کانتینرهای محدود رایج است)، سرور در حالت **echo** بالا می‌آید: اپ اندروید وصل می‌شود و تونل تست می‌شود، ولی اینترنت از VPN رد نمی‌شود. خروجی نصب صریح می‌گوید کدام حالت بالا آمده (`mode: tun` یا `mode: echo`). برای VPN کامل، سرور باید TUN و NAT را اجازه بدهد.

## خروجی نصب

در پایان، مشخصات کامل اتصال چاپ می‌شود: `server`، `port`، `server_pub`، `user_id` و `psk`. همین‌ها را در اپ اندروید ZenVeil وارد کن.

## چه چیزی اینجاست

- `install.sh` — اسکریپت نصب: باینری را دانلود می‌کند، SHA-256 آن را با مقدار پین‌شده داخل اسکریپت چک می‌کند و سرور را با systemd یا مستقیم در پس‌زمینه بالا می‌آورد.
- `zenveil-server.b64` — باینری سرور به صورت base64 (ابزار آپلود فقط فایل متنی قبول می‌کند).
- `SHA256SUMS` — هش باینری و اسکریپت برای بررسی دستی.

## امنیت

- هیچ کلید خصوصی، PSK یا کانفیگی در این ریپو نیست. سرور هنگام اولین اجرا کلید و PSK خودش را روی همان سرور می‌سازد و در `/etc/zenveil/server.conf` (فقط root) نگه می‌دارد.
- اجرای اسکریپت از اینترنت با `curl | sh` یعنی به این ریپو اعتماد می‌کنی؛ قبل از اجرا می‌توانی `install.sh` را بخوانی. هش باینری داخل اسکریپت پین شده و هنگام نصب بررسی می‌شود.
- PSK در خروجی نصب روی ترمینال خودت چاپ می‌شود؛ آن خروجی را برای کسی نفرست.

## بعد از نصب

اگر اپ وصل نشد، پورت انتخابی را در فایروال یا پنل ارائه‌دهنده سرور برای هر دو UDP و TCP باز کن.
