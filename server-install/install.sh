#!/bin/sh
# ZenVeil VPN server one-command installer for Ubuntu (x86_64).
# Usage: curl -fsSL https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install/install.sh | sudo sh
# Optional port: ... | sudo sh -s -- 26769
# No keys are shipped in this repo: the server generates its own secret + user PSK
# on first start into /etc/zenveil/server.conf (root-only). Keep that file private.
set -eu
PORT="${1:-26769}"
BASE="https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install"
# Pinned SHA-256 of the zerveil-server binary (after base64 decode).
BIN_SHA256="e120f3370f0c4ad8aa4a6f13bad52a5dd076643da691d990efb250b8b3ac2585"

if [ "$(id -u)" -ne 0 ]; then
  echo "Run as root: curl -fsSL $BASE/install.sh | sudo sh" >&2
  exit 1
fi
case "$(uname -m)" in
  x86_64|amd64) ;;
  *) echo "Only x86_64 is supported by this binary (got $(uname -m))." >&2; exit 1 ;;
esac

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
echo "Downloading ZenVeil server binary..."
curl -fsSL "$BASE/zenveil-server.b64" -o "$TMP/zenveil-server.b64"
base64 -d "$TMP/zenveil-server.b64" > "$TMP/zenveil-server"
echo "$BIN_SHA256  $TMP/zenveil-server" | sha256sum -c -
install -m 755 "$TMP/zenveil-server" /usr/local/bin/zenveil-server
mkdir -p /etc/zenveil
chmod 700 /etc/zenveil

cat > /etc/systemd/system/zenveil.service <<EOF
[Unit]
Description=ZenVeil VPN server
After=network-online.target
Wants=network-online.target

[Service]
ExecStart=/usr/local/bin/zenveil-server 0.0.0.0:$PORT --config /etc/zenveil/server.conf --tun
ExecStartPost=/bin/sh -c 'sleep 1; ip addr add 10.8.0.1/24 dev zenveil0; ip link set zenveil0 up; sysctl -w net.ipv4.ip_forward=1; iptables -t nat -C POSTROUTING -s 10.8.0.0/24 -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -s 10.8.0.0/24 -j MASQUERADE; iptables -C FORWARD -i zenveil0 -j ACCEPT 2>/dev/null || iptables -A FORWARD -i zenveil0 -j ACCEPT; iptables -C FORWARD -o zenveil0 -m state --state RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || iptables -A FORWARD -o zenveil0 -m state --state RELATED,ESTABLISHED -j ACCEPT'
Restart=always
RestartSec=3
AmbientCapabilities=CAP_NET_ADMIN
CapabilityBoundingSet=CAP_NET_ADMIN

[Install]
WantedBy=multi-user.target
EOF

if command -v ufw >/dev/null 2>&1; then
  ufw allow "$PORT/udp" >/dev/null 2>&1 || true
  ufw allow "$PORT/tcp" >/dev/null 2>&1 || true
fi

systemctl daemon-reload
systemctl enable --now zenveil
sleep 2
systemctl --no-pager status zenveil | head -15 || true
echo
echo "=== مقادیر لازم برای اپ اندروید ZenVeil ==="
echo "server: <آدرس همین سرور>   port: $PORT"
journalctl -u zenveil -n 30 --no-pager | grep -E "server_pub|user_id" || true
echo "PSK داخل /etc/zenveil/server.conf است (خط user=)؛ آن را فقط برای خودت نگه دار:"
echo "  sudo grep '^user=' /etc/zenveil/server.conf"
echo "اگر وصل نشد، پورت $PORT را در فایروال/پنل سرور برای UDP و TCP باز کن."
