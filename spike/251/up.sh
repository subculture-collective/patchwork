#!/usr/bin/env bash
# Starts a throwaway relay on this machine only, the web app and the harness.
set -euo pipefail
cd "$(dirname "$0")/../.."
work="${RUNNER_TEMP:-/tmp}/spike-251"; mkdir -p "$work"
if [ "$(uname)" = Darwin ]; then ip=$(ipconfig getifaddr "$(route -n get default | sed -n "s/.*interface: //p")"); else ip=$(ip -4 route get 192.0.2.1 | sed -n 's/.* src \([0-9.]*\).*/\1/p'); fi
if command -v turnserver >/dev/null; then
  SPIKE_TURN_SECRET=$(openssl rand -hex 24); export SPIKE_TURN_SECRET
  export SPIKE_TURN_URL="turn:$ip:3478?transport=udp"
  umask 077
  cat > "$work/turn.conf" <<CONF
listening-ip=$ip
relay-ip=$ip
listening-port=3478
min-port=49160
max-port=49300
realm=patchwork.invalid
use-auth-secret
static-auth-secret=$SPIKE_TURN_SECRET
fingerprint
no-tls
no-dtls
no-cli
log-file=$work/turn.log
simple-log
CONF
  nohup turnserver -c "$work/turn.conf" > "$work/turn.out" 2>&1 &
fi
PATCHWORK_DEV_API_TARGET=http://127.0.0.1:47251 VITE_DATA_MODE=api nohup npm run dev -w @patchwork/web -- --host localhost --port 5173 --strictPort > "$work/vite.log" 2>&1 &
SPIKE_EVIDENCE="$work/evidence.jsonl" nohup node --import tsx spike/251/harness.ts > "$work/harness.log" 2>&1 &
for _ in $(seq 60); do
  curl -sf http://127.0.0.1:47251/spike/health >/dev/null && curl -sf http://localhost:5173/spike-251.html >/dev/null && { echo ready; exit 0; }
  sleep 1
done
tail -20 "$work"/*.log; exit 1
