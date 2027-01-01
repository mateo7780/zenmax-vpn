#!/bin/sh
# ZenVeil server one-command installer (Ubuntu x86_64, VM or container).
# Usage as root (container, no sudo needed):
#   curl -fsSL https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install/install.sh | sh
# Usage with sudo on a normal server:
#   curl -fsSL https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install/install.sh | sudo sh
# Optional args: [port] [public-host] [tls-sni]
#   defaults: 26769 cz-prg03.altare.global www.microsoft.com
# ZenVeil 0.6.0 layered path: TCP -> TLS 1.3 -> HTTP Upgrade ->
# WebSocket binary -> ZenVeil AEAD -> IP/proxy. Raw TLS (v0.5 client)
# and UDP remain as fallbacks on the same port.
# Real TLS 1.3 runs on the same TCP port: a self-signed certificate is
# generated on first install into /etc/zenveil/tls-cert.der (kept across
# reinstalls, so the pinned fingerprint in the app stays valid) and the
# app pins its SHA-256 fingerprint. No domain or purchased certificate
# is needed. The SNI is only a cover name and can be changed in the app.
#
# Works without systemd: if systemd is not running (typical container),
# the server is started directly in the background with nohup, logs go to
# /var/log/zenveil.log and the pid to /run/zenveil.pid.
# No TUN is needed: the server runs a userspace NAT proxy (TCP/UDP/ICMP
# terminated in-process and proxied out of this machine's network), so
# internet traffic exits via this server even in a restricted container
# without /dev/net/tun or CAP_NET_ADMIN. If TUN+NAT happen to be
# available they are used instead (kernel forwarding).
#
# No keys are shipped in this repo: the server generates its own secret +
# user PSK on first start into /etc/zenveil/server.conf (root-only).
set -eu
PORT="${1:-26769}"
HOST="${2:-cz-prg03.altare.global}"
TLS_SNI="${3:-www.microsoft.com}"
TLS_CERT="/etc/zenveil/tls-cert.der"
TLS_KEY="/etc/zenveil/tls-key.der"
TLS_ARGS="--tls-cert $TLS_CERT --tls-key $TLS_KEY --tls-sni $TLS_SNI"
BASE="https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install"
# Pinned SHA-256 of the zerveil-server binary (after base64 decode).
BIN_SHA256="3f15e55a28e5446a1a9453593e15e41edec2824e7b43e505cba98f9576efbe0b"
BIN="/usr/local/bin/zenveil-server"
CONF="/etc/zenveil/server.conf"
LOG="/var/log/zenveil.log"
PIDFILE="/run/zenveil.pid"
MODE="proxy"

if [ "$(id -u)" -ne 0 ]; then
  echo "Run as root (in a container you already are root; on a server use sudo)." >&2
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
mkdir -p /usr/local/bin /etc/zenveil /var/log /run
chmod 700 /etc/zenveil
cp "$TMP/zenveil-server" "$BIN"
chmod 755 "$BIN"

if command -v ufw >/dev/null 2>&1; then
  ufw allow "$PORT/udp" >/dev/null 2>&1 || true
  ufw allow "$PORT/tcp" >/dev/null 2>&1 || true
fi

# Stop a previous direct (non-systemd) instance from an earlier run.
if [ -f "$PIDFILE" ]; then
  OLD_PID=$(cat "$PIDFILE" 2>/dev/null || true)
  if [ -n "${OLD_PID:-}" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    kill "$OLD_PID" 2>/dev/null || true
    sleep 1
    kill -9 "$OLD_PID" 2>/dev/null || true
  fi
  rm -f "$PIDFILE"
fi

have_systemd() {
  command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]
}

tun_possible() {
  [ -e /dev/net/tun ] && command -v ip >/dev/null 2>&1 && command -v iptables >/dev/null 2>&1
}

setup_nat() {
  ip addr add 10.8.0.1/24 dev zenveil0 2>/dev/null || true
  ip link set zenveil0 up || return 1
  if [ "$(cat /proc/sys/net/ipv4/ip_forward 2>/dev/null || echo 0)" != "1" ]; then
    sysctl -w net.ipv4.ip_forward=1 >/dev/null 2>&1 || return 1
  fi
  iptables -t nat -C POSTROUTING -s 10.8.0.0/24 -j MASQUERADE 2>/dev/null \
    || iptables -t nat -A POSTROUTING -s 10.8.0.0/24 -j MASQUERADE || return 1
  iptables -C FORWARD -i zenveil0 -j ACCEPT 2>/dev/null \
    || iptables -A FORWARD -i zenveil0 -j ACCEPT || return 1
  iptables -C FORWARD -o zenveil0 -m state --state RELATED,ESTABLISHED -j ACCEPT 2>/dev/null \
    || iptables -A FORWARD -o zenveil0 -m state --state RELATED,ESTABLISHED -j ACCEPT || return 1
  return 0
}

start_direct() {
  # $1 = "--tun" or ""
  : > "$LOG"
  if [ -n "$1" ]; then
    nohup "$BIN" "0.0.0.0:$PORT" --config "$CONF" $TLS_ARGS --tun >>"$LOG" 2>&1 </dev/null &
  else
    nohup "$BIN" "0.0.0.0:$PORT" --config "$CONF" $TLS_ARGS >>"$LOG" 2>&1 </dev/null &
  fi
  echo $! > "$PIDFILE"
  sleep 2
  kill -0 "$(cat "$PIDFILE")" 2>/dev/null
}

print_details() {
  # $1 = where to read server_pub from: "log" or "journal"
  if [ "$1" = "journal" ]; then
    PUB=$(journalctl -u zenveil -n 50 --no-pager 2>/dev/null | sed -n 's/.*server_pub=//p' | tail -1)
  else
    PUB=$(sed -n 's/.*server_pub=//p' "$LOG" 2>/dev/null | tail -1)
  fi
  if [ "$1" = "journal" ]; then
    TLS_FP=$(journalctl -u zenveil -n 50 --no-pager 2>/dev/null | sed -n 's/.*tls_fingerprint=//p' | tail -1)
  else
    TLS_FP=$(sed -n 's/.*tls_fingerprint=//p' "$LOG" 2>/dev/null | tail -1)
  fi
  USER_LINE=$(sed -n 's/^user=//p' "$CONF" 2>/dev/null | head -1)
  USER_ID=$(printf '%s' "$USER_LINE" | cut -d: -f1)
  PSK=$(printf '%s' "$USER_LINE" | cut -d: -f2)
  echo
  echo "=== مشخصات کامل اتصال برای اپ اندروید ZenVeil ==="
  echo "server:     $HOST"
  echo "port:       $PORT"
  echo "server_pub: $PUB"
  echo "user_id:    $USER_ID"
  echo "psk:        $PSK"
  echo "tls_sni:    $TLS_SNI"
  echo "tls_fingerprint: $TLS_FP"
  echo "mode:       $MODE"
  echo "در اپ ZenVeil 0.6.0 فیلد «اثر انگشت گواهی TLS» را با tls_fingerprint بالا پر کن؛ بقیه مشخصات همان قبلی است. وضعیت اتصال باید «سه‌لایه TLS/WebSocket/ZenVeil» باشد."
  if [ "$MODE" = "tun" ]; then
    echo "TUN و NAT بالا آمد؛ ترافیک اینترنت از تونل رد می‌شود."
  else
    echo "حالت پروکسی کاربری بالا آمد (بدون نیاز به TUN): اینترنت از همین سرور رد می‌شود."
    echo "در اپ وصل شو و برای چک کردن IP خروجی، api.ipify.org را باز کن؛ باید IP همین سرور (چک) را نشان بدهد."
  fi
  echo "اگر اپ وصل نشد، پورت $PORT را در پنل altare برای UDP و TCP باز کن."
}

if have_systemd; then
  echo "systemd found: installing service..."
  cat > /etc/systemd/system/zenveil.service <<EOF
[Unit]
Description=ZenVeil VPN server
After=network-online.target
Wants=network-online.target

[Service]
ExecStart=$BIN 0.0.0.0:$PORT --config $CONF $TLS_ARGS --tun
ExecStartPost=/bin/sh -c 'sleep 1; ip addr add 10.8.0.1/24 dev zenveil0; ip link set zenveil0 up; sysctl -w net.ipv4.ip_forward=1; iptables -t nat -C POSTROUTING -s 10.8.0.0/24 -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -s 10.8.0.0/24 -j MASQUERADE; iptables -C FORWARD -i zenveil0 -j ACCEPT 2>/dev/null || iptables -A FORWARD -i zenveil0 -j ACCEPT; iptables -C FORWARD -o zenveil0 -m state --state RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || iptables -A FORWARD -o zenveil0 -m state --state RELATED,ESTABLISHED -j ACCEPT'
Restart=always
RestartSec=3
AmbientCapabilities=CAP_NET_ADMIN
CapabilityBoundingSet=CAP_NET_ADMIN

[Install]
WantedBy=multi-user.target
EOF
  systemctl daemon-reload
  if systemctl enable --now zenveil && sleep 2 && systemctl is-active --quiet zenveil; then
    MODE="tun"
    systemctl --no-pager status zenveil | head -15 || true
    print_details journal
    exit 0
  fi
  echo "systemd service failed; falling back to direct background run (proxy mode)."
  systemctl stop zenveil 2>/dev/null || true
else
  echo "No systemd (container?): running the server directly in the background."
fi

# Direct run: try TUN first when it looks possible, else proxy mode.
if tun_possible; then
  echo "Trying TUN mode..."
  if start_direct --tun && setup_nat; then
    MODE="tun"
  else
    echo "TUN/NAT failed in this environment; restarting in proxy mode."
    if [ -f "$PIDFILE" ]; then
      kill "$(cat "$PIDFILE")" 2>/dev/null || true
      sleep 1
    fi
    MODE="proxy"
    if ! start_direct ""; then
      echo "Server failed to start. Log:" >&2
      cat "$LOG" >&2 || true
      exit 1
    fi
  fi
else
  echo "No /dev/net/tun or ip/iptables: userspace proxy mode (internet still passes)."
  MODE="proxy"
  if ! start_direct ""; then
    echo "Server failed to start. Log:" >&2
    cat "$LOG" >&2 || true
    exit 1
  fi
fi

echo "ZenVeil is running in background (pid $(cat "$PIDFILE"), log $LOG)."
echo "Stop it with: kill \$(cat $PIDFILE)"
print_details log
