#!/bin/sh
# ZenVeil server one-command installer (Ubuntu x86_64, VM or container).
# Usage as root (container, no sudo needed):
#   curl -fsSL https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install/install.sh | sh
# Usage with sudo on a normal server:
#   curl -fsSL https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install/install.sh | sudo sh
# Optional args: [port] [public-host] [tls-sni] [reality-target-sni]
#   defaults: 26769 cz-prg03.altare.global www.microsoft.com www.microsoft.com
#
# ZenVeil 0.7.0 path (REALITY is the OUTERMOST layer):
#   TCP -> REALITY (official Xray-core sidecar, borrowed real-site
#   TLS handshake; unauthenticated probes are forwarded to the real
#   target site) -> inner TLS 1.3 -> HTTP Upgrade/WebSocket ->
#   ZenVeil AEAD -> IP/proxy.
# Wrapping REALITY inside another TLS would hide it from the DPI and
# expose only that outer TLS, defeating its purpose; the inner TLS
# therefore travels INSIDE REALITY.
#
# Layout on this machine:
#   Xray listens TCP 0.0.0.0:$PORT (REALITY inbound) and forwards
#   authenticated streams only to 127.0.0.1:26770 (redirect +
#   firewall rules lock the destination; it is not an open proxy).
#   ZenVeil listens UDP 0.0.0.0:$PORT (fallback) and TCP
#   127.0.0.1:26770 (inner TLS/WebSocket, localhost only).
#
# Xray-core is the unmodified official release binary (MPL-2.0,
# https://github.com/XTLS/Xray-core), downloaded from GitHub and
# verified against the pinned SHA-256 below before install.
# No keys are shipped in this repo: ZenVeil keys/PSK and REALITY
# uuid/x25519/shortId are generated on this server on first install
# into /etc/zenveil/ (root-only) and kept across reinstalls.
#
# Works without systemd (container): both processes run directly in
# the background with nohup; logs in /var/log/zenveil*.log, pids in
# /run/zenveil*.pid. No TUN needed: userspace proxy mode passes
# internet traffic even without /dev/net/tun or CAP_NET_ADMIN.
set -eu
PORT="${1:-26769}"
HOST="${2:-cz-prg03.altare.global}"
TLS_SNI="${3:-www.microsoft.com}"
REALITY_SNI="${4:-www.microsoft.com}"
INNER_PORT=26770
TLS_CERT="/etc/zenveil/tls-cert.der"
TLS_KEY="/etc/zenveil/tls-key.der"
TLS_ARGS="--tls-cert $TLS_CERT --tls-key $TLS_KEY --tls-sni $TLS_SNI --tcp-listen 127.0.0.1:$INNER_PORT"
BASE="https://raw.githubusercontent.com/mateo7780/zenmax-vpn/main/server-install"
# Pinned SHA-256 of the zerveil-server binary (after base64 decode).
BIN_SHA256="f625e9a9d8e353f5a742d4e50e9ad257a89d3347a15548d0ff2920fae55d5d4b"
BIN="/usr/local/bin/zenveil-server"
CONF="/etc/zenveil/server.conf"
LOG="/var/log/zenveil.log"
PIDFILE="/run/zenveil.pid"
MODE="proxy"
# Official Xray-core release (REALITY cover). Pinned version+hash.
XRAY_VERSION="v26.12.31"
XRAY_ZIP_SHA256="0bbcb82064445b3bac014f36769a5edb0450572648663980b37348c4ecd2b6dd"
XRAY_URL="https://github.com/XTLS/Xray-core/releases/download/$XRAY_VERSION/Xray-linux-64.zip"
XRAY_BIN="/usr/local/bin/zenveil-xray"
XRAY_CONF="/etc/zenveil/xray-server.json"
XRAY_LOG="/var/log/zenveil-xray.log"
XRAY_PIDFILE="/run/zenveil-xray.pid"
REALITY_CONF="/etc/zenveil/reality.conf"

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

echo "Downloading official Xray-core $XRAY_VERSION (REALITY cover)..."
curl -fsSL "$XRAY_URL" -o "$TMP/xray.zip"
echo "$XRAY_ZIP_SHA256  $TMP/xray.zip" | sha256sum -c -
if command -v unzip >/dev/null 2>&1; then
  unzip -o -q "$TMP/xray.zip" xray LICENSE -d "$TMP/xray-out"
elif command -v python3 >/dev/null 2>&1; then
  python3 - "$TMP/xray.zip" "$TMP/xray-out" <<'PYEOF'
import sys, zipfile
z = zipfile.ZipFile(sys.argv[1])
for name in ("xray", "LICENSE"):
    z.extract(name, sys.argv[2])
PYEOF
else
  echo "Need unzip or python3 to unpack Xray." >&2
  exit 1
fi
cp "$TMP/xray-out/xray" "$XRAY_BIN"
chmod 755 "$XRAY_BIN"
cp "$TMP/xray-out/LICENSE" /etc/zenveil/Xray-core-LICENSE
"$XRAY_BIN" version | head -1

# REALITY identity: generate once, keep across reinstalls.
if [ ! -f "$REALITY_CONF" ]; then
  R_UUID=$("$XRAY_BIN" uuid)
  R_KEYS=$("$XRAY_BIN" x25519)
  R_PRIV=$(printf '%s\n' "$R_KEYS" | sed -n 's/^PrivateKey: //p')
  R_PUB=$(printf '%s\n' "$R_KEYS" | sed -n 's/^Password (PublicKey): //p')
  R_SHORT=$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')
  umask 077
  cat > "$REALITY_CONF" <<EOF
reality_uuid=$R_UUID
reality_private_key=$R_PRIV
reality_password=$R_PUB
reality_short_id=$R_SHORT
EOF
  chmod 600 "$REALITY_CONF"
  echo "Generated REALITY identity in $REALITY_CONF (keep it private)."
fi
R_UUID=$(sed -n 's/^reality_uuid=//p' "$REALITY_CONF")
R_PRIV=$(sed -n 's/^reality_private_key=//p' "$REALITY_CONF")
R_PUB=$(sed -n 's/^reality_password=//p' "$REALITY_CONF")
R_SHORT=$(sed -n 's/^reality_short_id=//p' "$REALITY_CONF")

# Xray server config: REALITY inbound on the public TCP port,
# authenticated streams redirected ONLY to the inner ZenVeil port.
umask 077
cat > "$XRAY_CONF" <<EOF
{
  "log": {"loglevel": "warning"},
  "inbounds": [{
    "listen": "0.0.0.0",
    "port": $PORT,
    "protocol": "vless",
    "settings": {
      "clients": [{"id": "$R_UUID"}],
      "decryption": "none"
    },
    "streamSettings": {
      "network": "tcp",
      "security": "reality",
      "realitySettings": {
        "target": "$REALITY_SNI:443",
        "serverNames": ["$REALITY_SNI"],
        "privateKey": "$R_PRIV",
        "shortIds": ["$R_SHORT"]
      }
    }
  }],
  "outbounds": [{
    "protocol": "freedom",
    "tag": "inner",
    "settings": {
      "redirect": "127.0.0.1:$INNER_PORT",
      "firewall": [
        {"action": "allow", "network": "tcp",
         "ip": ["127.0.0.1/32"], "port": "$INNER_PORT"},
        {"action": "block"}
      ]
    }
  }]
}
EOF
chmod 600 "$XRAY_CONF"
"$XRAY_BIN" run -test -config "$XRAY_CONF" >/dev/null
echo "Xray REALITY config OK (target $REALITY_SNI:443, inner 127.0.0.1:$INNER_PORT)."

if command -v ufw >/dev/null 2>&1; then
  ufw allow "$PORT/udp" >/dev/null 2>&1 || true
  ufw allow "$PORT/tcp" >/dev/null 2>&1 || true
fi

stop_pidfile() {
  if [ -f "$1" ]; then
    OLD_PID=$(cat "$1" 2>/dev/null || true)
    if [ -n "${OLD_PID:-}" ] && kill -0 "$OLD_PID" 2>/dev/null; then
      kill "$OLD_PID" 2>/dev/null || true
      sleep 1
      kill -9 "$OLD_PID" 2>/dev/null || true
    fi
    rm -f "$1"
  fi
}
stop_pidfile "$PIDFILE"
stop_pidfile "$XRAY_PIDFILE"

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

start_xray_direct() {
  : > "$XRAY_LOG"
  nohup "$XRAY_BIN" run -config "$XRAY_CONF" >>"$XRAY_LOG" 2>&1 </dev/null &
  echo $! > "$XRAY_PIDFILE"
  sleep 2
  kill -0 "$(cat "$XRAY_PIDFILE")" 2>/dev/null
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
    TLS_FP=$(journalctl -u zenveil -n 50 --no-pager 2>/dev/null | sed -n 's/.*tls_fingerprint=//p' | tail -1)
  else
    PUB=$(sed -n 's/.*server_pub=//p' "$LOG" 2>/dev/null | tail -1)
    TLS_FP=$(sed -n 's/.*tls_fingerprint=//p' "$LOG" 2>/dev/null | tail -1)
  fi
  USER_LINE=$(sed -n 's/^user=//p' "$CONF" 2>/dev/null | head -1)
  USER_ID=$(printf '%s' "$USER_LINE" | cut -d: -f1)
  PSK=$(printf '%s' "$USER_LINE" | cut -d: -f2)
  echo
  echo "=== مشخصات کامل اتصال برای اپ اندروید ZenVeil 0.7.0 ==="
  echo "server:     $HOST"
  echo "port:       $PORT"
  echo "server_pub: $PUB"
  echo "user_id:    $USER_ID"
  echo "psk:        $PSK"
  echo "tls_sni:    $TLS_SNI"
  echo "tls_fingerprint: $TLS_FP"
  echo "reality_uuid:     $R_UUID"
  echo "reality_password: $R_PUB"
  echo "reality_short_id: $R_SHORT"
  echo "reality_sni:      $REALITY_SNI"
  echo "mode:       $MODE"
  echo "در اپ ZenVeil 0.7.0 فیلدهای REALITY بالا را هم وارد کن. وضعیت اتصال باید «REALITY بیرونی ← TLS داخلی ← WebSocket ← ZenVeil» باشد."
  if [ "$MODE" = "tun" ]; then
    echo "TUN و NAT بالا آمد؛ ترافیک اینترنت از تونل رد می‌شود."
  else
    echo "حالت پروکسی کاربری بالا آمد (بدون نیاز به TUN): اینترنت از همین سرور رد می‌شود."
    echo "در اپ وصل شو و برای چک کردن IP خروجی، api.ipify.org را باز کن؛ باید IP همین سرور (چک) را نشان بدهد."
  fi
  echo "اگر اپ وصل نشد، پورت $PORT را در پنل altare برای UDP و TCP باز کن."
  echo "هشدار: این خروجی شامل PSK و مشخصات REALITY است؛ برای کسی نفرست."
}

if have_systemd; then
  echo "systemd found: installing services..."
  cat > /etc/systemd/system/zenveil-xray.service <<EOF
[Unit]
Description=ZenVeil REALITY cover (Xray-core)
After=network-online.target
Wants=network-online.target

[Service]
ExecStart=$XRAY_BIN run -config $XRAY_CONF
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
EOF
  cat > /etc/systemd/system/zenveil.service <<EOF
[Unit]
Description=ZenVeil VPN server
After=network-online.target zenveil-xray.service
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
  systemctl enable --now zenveil-xray || true
  if systemctl enable --now zenveil && sleep 2 && systemctl is-active --quiet zenveil && systemctl is-active --quiet zenveil-xray; then
    MODE="tun"
    systemctl --no-pager status zenveil zenveil-xray | head -20 || true
    print_details journal
    exit 0
  fi
  echo "systemd services failed; falling back to direct background run (proxy mode)."
  systemctl stop zenveil zenveil-xray 2>/dev/null || true
else
  echo "No systemd (container?): running both processes directly in the background."
fi

# Direct run: ZenVeil first (inner port), then Xray REALITY cover.
if tun_possible; then
  echo "Trying TUN mode..."
  if start_direct --tun && setup_nat; then
    MODE="tun"
  else
    echo "TUN/NAT failed in this environment; restarting in proxy mode."
    stop_pidfile "$PIDFILE"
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

if ! start_xray_direct; then
  echo "Xray REALITY cover failed to start. Log:" >&2
  cat "$XRAY_LOG" >&2 || true
  exit 1
fi

echo "ZenVeil running (pid $(cat "$PIDFILE"), log $LOG)."
echo "Xray REALITY cover running (pid $(cat "$XRAY_PIDFILE"), log $XRAY_LOG)."
echo "Stop both with: kill \$(cat $PIDFILE) \$(cat $XRAY_PIDFILE)"
print_details log
