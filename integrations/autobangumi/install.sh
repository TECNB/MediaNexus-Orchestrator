#!/usr/bin/env bash
# Called only by Media/deploy.sh after its main release gate and exact-SHA checkout.
set -Eeuo pipefail
SOURCE_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
AB_DIR="${1:?AutoBangumi runtime directory required}"
SOURCE_SHA="${2:?origin/main commit required}"
CHECK_ONLY="${3:-}"
[[ -z "$CHECK_ONLY" || "$CHECK_ONLY" == --check-only ]]
CONTAINER="oracle-autobangumi"
[[ "$SOURCE_SHA" =~ ^[0-9a-f]{40}$ ]] || { echo 'Invalid source SHA' >&2; exit 1; }
[[ "$(git -C "$SOURCE_DIR" rev-parse HEAD)" == "$SOURCE_SHA" ]]
REPO_ROOT="$(git -C "$SOURCE_DIR" rev-parse --show-toplevel)"
git -C "$REPO_ROOT" diff --quiet HEAD -- integrations/autobangumi
PLUGIN_DIR="$AB_DIR/config/plugins/local/medianexus-bridge"
[[ -d "$PLUGIN_DIR" ]] || { echo 'Existing configured bridge required' >&2; exit 1; }

# Exercise the actual installed SDK/host in a separate process with synthetic loopback HTTP.
CHECK_DIR="/tmp/medianexus-bridge-check-$SOURCE_SHA-$$"
cleanup() { docker exec "$CONTAINER" rm -rf "$CHECK_DIR" >/dev/null; }
trap cleanup EXIT
docker cp "$SOURCE_DIR/plugin" "$CONTAINER:$CHECK_DIR" >/dev/null
docker cp "$SOURCE_DIR/check_runtime.py" "$CONTAINER:$CHECK_DIR/check_runtime.py" >/dev/null
docker exec "$CONTAINER" python "$CHECK_DIR/check_runtime.py"
docker exec -e AB_SRC=/app -e PI_SCRATCH_DIR=/tmp "$CONTAINER" python "$CHECK_DIR/check_bridge.py"
docker exec -e AB_SRC=/app -e PI_SCRATCH_DIR=/tmp "$CONTAINER" python "$CHECK_DIR/check_subscription_routes.py"
[[ "$CHECK_ONLY" != --check-only ]] || exit 0

CHANGED=false
for name in medianexus_bridge.py subscription_routes.py plugin.toml; do
  cmp -s "$SOURCE_DIR/plugin/medianexus-bridge/$name" "$PLUGIN_DIR/$name" || CHANGED=true
done
if [[ "$CHANGED" == true ]]; then
  BACKUP="$AB_DIR/releases/medianexus-bridge-$(date -u +%Y%m%dT%H%M%SZ)-$$"
  mkdir -p -m 0700 "$BACKUP"
  cp -a "$PLUGIN_DIR" "$BACKUP/medianexus-bridge"
  cp -p "$AB_DIR/config/config.json" "$BACKUP/config.private.json"
  chmod 0700 "$BACKUP"
  # Stage every source file before switching; restore all files on install/restart error.
  restore_plugin() {
    for name in medianexus_bridge.py subscription_routes.py plugin.toml; do
      if [[ -f "$BACKUP/medianexus-bridge/$name" ]]; then
        cp -p "$BACKUP/medianexus-bridge/$name" "$PLUGIN_DIR/$name"
      else
        rm -f "$PLUGIN_DIR/$name"
      fi
      rm -f "$PLUGIN_DIR/$name.new"
    done
    echo "AB_PLUGIN_RESTORED backup=$BACKUP" >&2
  }
  trap 'restore_plugin; cleanup' ERR
  for name in medianexus_bridge.py subscription_routes.py plugin.toml; do
    install -m 0644 "$SOURCE_DIR/plugin/medianexus-bridge/$name" "$PLUGIN_DIR/$name.new"
  done
  for name in medianexus_bridge.py subscription_routes.py plugin.toml; do
    mv "$PLUGIN_DIR/$name.new" "$PLUGIN_DIR/$name"
  done
  docker restart "$CONTAINER" >/dev/null
  trap - ERR
  echo "AB_PLUGIN_UPDATED backup=$BACKUP"
else
  echo 'AB_PLUGIN_UNCHANGED (no restart)'
fi
python3 - "$SOURCE_SHA" "$PLUGIN_DIR" <<'PY'
import hashlib, json, pathlib, sys
sha, directory = sys.argv[1], pathlib.Path(sys.argv[2])
evidence = {'repository': 'MediaNexus-Orchestrator', 'commit': sha,
            'files': {name: hashlib.sha256((directory / name).read_bytes()).hexdigest()
                      for name in ('medianexus_bridge.py', 'subscription_routes.py', 'plugin.toml')}}
(directory.parent.parent / 'medianexus-source.json').write_text(json.dumps(evidence, indent=2) + '\n')
print('AB_PLUGIN_SOURCE', sha)
PY
