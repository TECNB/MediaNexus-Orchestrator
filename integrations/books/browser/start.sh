#!/usr/bin/env bash
set -euo pipefail

export DISPLAY="${DISPLAY:-:91}"
export HOME="${HOME:-/home/browser}"
PROFILE_DIR="${BROWSER_PROFILE_DIR:-/profile}"
START_URL="${BROWSER_START_URL:-about:blank}"
CDP_PORT="${CDP_TARGET_PORT:-9222}"
CDP_PROXY_PORT="${CDP_PROXY_PORT:-9223}"
VNC_GEOMETRY="${VNC_GEOMETRY:-1600x960}"

rm -f /tmp/.X91-lock /tmp/.X11-unix/X91
mkdir -p "$PROFILE_DIR"
rm -f "$PROFILE_DIR/SingletonLock" "$PROFILE_DIR/SingletonCookie" "$PROFILE_DIR/SingletonSocket"

Xtigervnc "$DISPLAY" -geometry "$VNC_GEOMETRY" -depth 24 -rfbport 5901 -localhost yes -SecurityTypes None -nolisten tcp >/dev/null 2>&1 &
vnc_pid=$!
sleep 1
kill -0 "$vnc_pid"

openbox >/dev/null 2>&1 &
websockify --web=/usr/share/novnc 0.0.0.0:6080 127.0.0.1:5901 >/dev/null 2>&1 &
python3 -B /opt/books-browser/cdp_proxy.py >/dev/null 2>&1 &

CHROMIUM_BIN="${CHROMIUM_BIN:-$(command -v chromium || command -v google-chrome)}"
exec "$CHROMIUM_BIN" \
  --user-data-dir="$PROFILE_DIR" \
  --remote-debugging-address=127.0.0.1 \
  --remote-debugging-port="$CDP_PORT" \
  --no-first-run \
  --no-sandbox \
  --disable-sync \
  --disable-background-networking \
  --disable-session-crashed-bubble \
  --no-default-browser-check \
  --disable-dev-shm-usage \
  --window-size=1560,920 \
  "$START_URL"
