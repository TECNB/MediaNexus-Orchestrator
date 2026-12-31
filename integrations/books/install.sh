#!/usr/bin/env bash
# Minimal deployment script for oracle-books-worker.
# NEVER touches oracle-kxo-browser or oracle-zlibrary-browser or their login volumes.
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
SITE_DIR="${BOOKS_SITE_DIR:-/srv/media/replicas/runtime/website-stage1}"
ENV_FILE="${BOOKS_ENV_FILE:-$SITE_DIR/books.env}"
PLATFORM="${DEPLOY_PLATFORM:-linux/arm64}"
REV="${1:-$(git -C "$SCRIPT_DIR/../.." rev-parse HEAD 2>/dev/null || echo local)}"
SHORT="${REV:0:7}"
IMAGE="medianexus-books-worker:${SHORT}"
CONTAINER="oracle-books-worker"

[[ -f "$ENV_FILE" ]] || { echo "ERROR: missing $ENV_FILE" >&2; exit 1; }
for dir in /srv/media/books/suwayomi/data/local /srv/media/books/library/novels /srv/media/books-shelf-auth; do
  [[ -d "$dir" ]] || { echo "ERROR: missing host directory $dir" >&2; exit 1; }
done
mkdir -p /srv/media/books/stage /srv/media/books/refresh /srv/media/books/catalog /srv/media/books/novel-catalog
chown -R 1001:1001 /srv/media/books/stage /srv/media/books/refresh /srv/media/books/catalog /srv/media/books/novel-catalog

echo "[books-worker] Building $IMAGE ($PLATFORM)"
docker build --platform "$PLATFORM" \
  --label "org.opencontainers.image.revision=${REV}" \
  -f "$SCRIPT_DIR/Dockerfile" \
  -t "$IMAGE" \
  "$SCRIPT_DIR"

echo "[books-worker] Recreating $CONTAINER (browsers untouched)"
docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
docker run -d \
  --name "$CONTAINER" \
  --network oracle-books \
  --network-alias books-worker \
  --init \
  --restart unless-stopped \
  --env-file "$ENV_FILE" \
  -v /srv/media/books/suwayomi/data/local:/library/manga \
  -v /srv/media/books/library/novels:/library/novels \
  -v /srv/media/books/stage:/stage \
  -v /srv/media/books/refresh:/refresh \
  -v /srv/media/books/catalog:/catalog \
  -v /srv/media/books/novel-catalog:/novel-catalog \
  -v /srv/media/books-shelf-auth:/run/books-shelf-auth:ro \
  "$IMAGE" >/dev/null

docker network connect oracle-services "$CONTAINER" >/dev/null 2>&1 || true
docker network connect --alias books-worker oracle-website-stage1 "$CONTAINER" >/dev/null 2>&1 || true

for i in $(seq 1 20); do
  if docker exec "$CONTAINER" python -m integrations.books.probe >/dev/null 2>&1; then
    echo "[books-worker] $CONTAINER healthy (attempt $i)"
    exit 0
  fi
  sleep 1
done

echo "[books-worker] ERROR: $CONTAINER failed health probe" >&2
docker logs --tail 50 "$CONTAINER" >&2 || true
exit 1
