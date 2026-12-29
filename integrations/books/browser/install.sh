#!/usr/bin/env bash
# First-time or on-demand launcher for the two pure-shell resident browser containers.
# Daily ./deploy.sh --books ONLY updates oracle-books-worker and NEVER restarts these browsers.
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
BOOKS_DIR="$(cd -- "$SCRIPT_DIR/.." && pwd)"
IMAGE="${BOOKS_BROWSER_IMAGE:-local/books-browser:1}"
NETWORK="${BOOKS_NETWORK:-oracle-books}"
TARGET="${1:-all}"

docker network inspect "$NETWORK" >/dev/null 2>&1 || docker network create "$NETWORK" >/dev/null

echo "[books-browser] Building image $IMAGE"
docker build -f "$SCRIPT_DIR/Dockerfile" -t "$IMAGE" "$BOOKS_DIR"

start_browser() {
  local name="$1"
  local novnc_port="$2"
  local profile_dir="$3"
  local start_url="$4"

  mkdir -p "$profile_dir"
  if docker container inspect "$name" >/dev/null 2>&1; then
    local running
    running="$(docker container inspect -f '{{.State.Running}}' "$name")"
    if [[ "$running" == "true" ]]; then
      echo "[books-browser] $name is already running (preserving login session); skipping recreate."
      return 0
    fi
    docker rm "$name" >/dev/null
  fi

  echo "[books-browser] Starting $name (noVNC 127.0.0.1:${novnc_port}, profile ${profile_dir})"
  docker run -d \
    --name "$name" \
    --network "$NETWORK" \
    --init \
    --shm-size 1g \
    --restart unless-stopped \
    -p "127.0.0.1:${novnc_port}:6080" \
    -v "${profile_dir}:/profile" \
    -e "BROWSER_START_URL=${start_url}" \
    "$IMAGE" >/dev/null

  for _ in $(seq 1 20); do
    if docker exec "$name" python3 -c "import urllib.request; [urllib.request.urlopen(f'http://127.0.0.1:{port}/json/version', timeout=2).read() for port in (9222, 9223)]" >/dev/null 2>&1; then
      echo "[books-browser] $name ready (CDP internal :9223, noVNC 127.0.0.1:${novnc_port})"
      return 0
    fi
    sleep 1
  done
  echo "[books-browser] ERROR: $name did not become ready" >&2
  return 1
}

case "$TARGET" in
  kxo)
    start_browser oracle-kxo-browser 16086 /srv/media/books/oracle-books-browser "https://kxo.moe/my.php"
    ;;
  zlibrary)
    start_browser oracle-zlibrary-browser 16087 /srv/media/books/oracle-zlibrary-browser "https://zh.z-library.sk/"
    ;;
  all)
    start_browser oracle-kxo-browser 16086 /srv/media/books/oracle-books-browser "https://kxo.moe/my.php"
    start_browser oracle-zlibrary-browser 16087 /srv/media/books/oracle-zlibrary-browser "https://zh.z-library.sk/"
    ;;
  *)
    echo "Usage: $0 [all|kxo|zlibrary]" >&2
    exit 1
    ;;
esac
