# ZenVeil server install

نصب سرور ZenVeil روی Ubuntu (x86_64) با یک دستور:

```sh
curl -fsSL https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install/install.sh | sudo sh
```

پورت پیش‌فرض `26769` (UDP+TCP) است. پورت دیگر:

```sh
curl -fsSL https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install/install.sh | sudo sh -s -- 26769
```

## چه چیزی اینجاست

- `install.sh` — اسکریپت نصب: باینری را دانلود می‌کند، SHA-256 آن را با مقدار پین‌شده داخل اسکریپت چک می‌کند، سرویس systemd با TUN و NAT می‌سازد و بالا می‌آورد.
- `zenveil-server.b64` — باینری سرور به صورت base64 (ابزار آپلود فقط فایل متنی قبول می‌کند).
- `SHA256SUMS` — هش باینری و اسکریپت برای بررسی دستی.

## امنیت

- هیچ کلید خصوصی، PSK یا کانفیگی در این ریپو نیست. سرور هنگام اولین اجرا کلید و PSK خودش را روی همان سرور می‌سازد و در `/etc/zenveil/server.conf` (فقط root) نگه می‌دارد.
- اجرای اسکریپت از اینترنت با `curl | sudo sh` یعنی به این ریپو اعتماد می‌کنی؛ قبل از اجرا می‌توانی `install.sh` را بخوانی. هش باینری داخل اسکریپت پین شده و هنگام نصب بررسی می‌شود.
- بعد از نصب، مقادیر لازم برای اپ اندروید (server_pub و user_id) در خروجی نصب و ژورنال سرویس دیده می‌شود و PSK فقط داخل فایل کانفیگ روی سرور است.

## بعد از نصب

اگر اپ وصل نشد، پورت انتخابی را در فایروال یا پنل ارائه‌دهنده سرور برای هر دو UDP و TCP باز کن. وضعیت سرویس:

```sh
sudo systemctl status zerveil
sudo journalctl -u zerveil -n 30 --no-pager
```
