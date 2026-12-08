#!/usr/bin/env bash
# One-time (and re-runnable) setup of the Wave Remote relay on a fresh Ubuntu 22.04/24.04 server,
# for example an AWS Lightsail instance.
#
# Before running: point the domain's DNS A record at this server's static IP and open ports 80 + 443.
#
# Usage (in the Lightsail browser terminal):
#   curl -fsSL https://raw.githubusercontent.com/waveretailer/Wave-Desktop-Remote/main/server/deploy/lightsail-setup.sh | sudo bash -s -- remote.waveretailer.com
#
# Running it again later pulls the newest server code and restarts it. The secret is kept.
set -euo pipefail

DOMAIN="${1:-remote.waveretailer.com}"
APP_DIR=/opt/wave-remote
DATA_DIR=/var/lib/wave-remote
ENV_FILE=/etc/wave-remote.env
REPO=https://github.com/waveretailer/Wave-Desktop-Remote.git

if [ "$(id -u)" -ne 0 ]; then
  echo "Please run with sudo." >&2
  exit 1
fi

echo "==> Installing system packages"
export DEBIAN_FRONTEND=noninteractive
apt-get update -y
apt-get install -y curl git ca-certificates gnupg openssl debian-keyring debian-archive-keyring apt-transport-https

echo "==> Installing Node.js 20"
if ! command -v node >/dev/null 2>&1 || [ "$(node -v | cut -c2- | cut -d. -f1)" -lt 18 ]; then
  curl -fsSL https://deb.nodesource.com/setup_20.x | bash -
  apt-get install -y nodejs
fi

echo "==> Installing Caddy (automatic HTTPS certificates)"
if ! command -v caddy >/dev/null 2>&1; then
  curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' \
    | gpg --dearmor --yes -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
  chmod o+r /usr/share/keyrings/caddy-stable-archive-keyring.gpg
  curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' \
    > /etc/apt/sources.list.d/caddy-stable.list
  chmod o+r /etc/apt/sources.list.d/caddy-stable.list
  apt-get update -y
  apt-get install -y caddy
fi

echo "==> Downloading the relay server"
id -u waveremote >/dev/null 2>&1 || useradd --system --home "$DATA_DIR" --shell /usr/sbin/nologin waveremote
if [ -d "$APP_DIR/.git" ]; then
  git -C "$APP_DIR" fetch --depth 1 origin main
  git -C "$APP_DIR" reset --hard origin/main
else
  git clone --depth 1 "$REPO" "$APP_DIR"
fi
cd "$APP_DIR/server"
npm install --omit=dev --no-audit --no-fund

echo "==> Writing settings"
mkdir -p "$DATA_DIR"
chown -R waveremote:waveremote "$DATA_DIR"
if [ ! -f "$ENV_FILE" ]; then
  # Shared with the WaveRetailer web app (secret WAVE_REMOTE_JWT_SECRET)
  SECRET="$(openssl rand -hex 32)"
  cat > "$ENV_FILE" <<EOF
PORT=8080
OPERATOR_JWT_SECRET=$SECRET
DATA_DIR=$DATA_DIR
EOF
  chmod 600 "$ENV_FILE"
fi

echo "==> Starting the relay as a service"
NODE_BIN="$(command -v node)"
cat > /etc/systemd/system/wave-remote.service <<EOF
[Unit]
Description=Wave Remote relay
After=network-online.target
Wants=network-online.target

[Service]
User=waveremote
EnvironmentFile=$ENV_FILE
WorkingDirectory=$APP_DIR/server
ExecStart=$NODE_BIN src/server.js
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable wave-remote >/dev/null
systemctl restart wave-remote

echo "==> Setting up https://$DOMAIN"
cat > /etc/caddy/Caddyfile <<EOF
$DOMAIN {
	reverse_proxy 127.0.0.1:8080
}
EOF
systemctl enable caddy >/dev/null
systemctl restart caddy

sleep 3
echo
if curl -fsS http://127.0.0.1:8080/healthz >/dev/null; then
  echo "Relay is running."
else
  echo "Relay did not start. Check: journalctl -u wave-remote -n 50" >&2
fi
echo
echo "Copy this value into WaveRetailer > Secrets as WAVE_REMOTE_JWT_SECRET:"
echo
grep '^OPERATOR_JWT_SECRET=' "$ENV_FILE" | cut -d= -f2-
echo
echo "Then open https://$DOMAIN/healthz in a browser. It should show {\"ok\":true,...}"
