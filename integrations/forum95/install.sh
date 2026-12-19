#!/bin/bash
# Reuse the existing private profile. Never run two Chromium processes on that volume.
set -euo pipefail
name=oracle-forum95-browser
volume=forum95-browser-profile
source_dir="$(cd "$(dirname "$0")" && pwd)"
docker volume inspect "$volume" >/dev/null
docker image inspect local/forum95-browser:1 >/dev/null
docker inspect "$name" >/dev/null
docker run --rm --network none -v "$source_dir:/app:ro" local/forum95-browser:1 python3 -B -c 'import runpy;runpy.run_path("/app/browser.py");runpy.run_path("/app/desktop.py")'
# Upgrade the embedded 8787 reader without ending the existing Chromium session.
# The old listener stays idle until the next ordinary container restart.
if docker exec "$name" grep -q "8787),Reader" /opt/forum95/browser.py; then
  docker exec "$name" test -S /tmp/.X11-unix/X91
  docker cp "$source_dir/." "$name:/opt/forum95/"
  docker exec -d -e DISPLAY=:91 -e HOME=/home/pwuser "$name" python3 -B /opt/forum95/browser.py --reader-only
  for i in {1..10}; do
    sleep 1
    if docker exec "$name" python3 -c 'import socket;socket.create_connection(("127.0.0.1",8788),2).close()' 2>/dev/null; then
      echo FORUM_READER_UP_SESSION_PRESERVED
      exit 0
    fi
  done
  echo 'ERROR: reader upgrade failed; existing browser retained' >&2
  exit 1
fi
old="$name-prev-$(date +%s)"
docker stop -t 20 "$name" >/dev/null
docker rename "$name" "$old"
docker update --restart=no "$old" >/dev/null
rollback() {
  docker rm -f "$name" >/dev/null 2>&1 || true
  docker rename "$old" "$name"
  docker update --restart=unless-stopped "$name" >/dev/null
  docker start "$name" >/dev/null
}
trap rollback ERR
subnet=$(docker network inspect forum95-private --format '{{(index .IPAM.Config 0).Subnet}}')
docker create --name "$name" --network name=forum95-private,gw-priority=1 -e PRIVATE_SUBNET="$subnet" --init --shm-size 768m --restart unless-stopped \
  --log-driver none -p 127.0.0.1:16084:6080 -v "$volume:/home/pwuser/.config/google-chrome-for-testing" \
  local/forum95-browser:1 bash /opt/forum95/start.sh >/dev/null
docker cp "$source_dir" "$name:/opt/forum95"
docker network connect oracle-website-stage1 "$name"
docker start "$name" >/dev/null
for i in {1..15}; do
  sleep 2
  if docker exec "$name" python3 -c 'import socket;socket.create_connection(("127.0.0.1",8788),2).close()' 2>/dev/null; then
    echo FORUM_BROWSER_UP
    exit 0
  fi
done
false
