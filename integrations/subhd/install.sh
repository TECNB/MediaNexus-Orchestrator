#!/usr/bin/env bash
# 沿用已配置好 Playwright、显示器与 noVNC 的专用容器和持久配置。
set -euo pipefail
container=subhd-playwright-lab
network=oracle-website-stage1
script="$(dirname "$0")/browser.py"
addr() { docker inspect -f '{{with index .NetworkSettings.Networks "oracle-website-stage1"}}{{.IPAddress}}{{end}}' "$container"; }
if [[ -z "$(addr)" ]]; then
  docker network connect --alias subhd-browser "$network" "$container"
fi
bind=$(addr)
[[ -n "$bind" ]]
docker cp "$script" "$container:/lab/subhd-next.py"
docker exec -i -e SUBHD_BIND="$bind" -e DISPLAY=:99 "$container" bash -s <<'INSTALL'
set -euo pipefail
cd /lab
python -m py_compile subhd-next.py
health() { curl --noproxy '*' -fsS --max-time 2 "http://$SUBHD_BIND:8786/health" >/dev/null 2>&1; }
if cmp -s subhd-next.py subhd.py && health; then exit 0; fi
[[ -S /tmp/.X11-unix/X99 ]]
previous=/lab/browser.py
if [[ -f subhd.py ]]; then previous=/lab/subhd.py; fi
pid=$(pgrep -f "^python -u $previous$" || true)
if [[ -n "$pid" ]]; then
  [[ "$pid" =~ ^[0-9]+$ ]]
  if [[ "$previous" == /lab/browser.py ]]; then
    python -c 'import json,urllib.request; assert json.load(urllib.request.urlopen("http://127.0.0.1:8765/command",b"{}",timeout=4))["mode"] == "automatic"'
  else
    health
  fi
  # 后台启动的 Python 会继承 shell 对 SIGINT 的忽略。
  kill -TERM "$pid"
  # 容器的 PID 1 可能未回收已退出的进程，此时 kill -0 仍成功。
  running() { pgrep -f "^python -u $previous$" | grep -Fxq "$pid"; }
  for i in {1..40}; do running || break; sleep .25; done
  if running; then echo 'SubHD worker did not stop' >&2; exit 1; fi
fi
if [[ -f subhd.py ]]; then cp -p subhd.py subhd-prev.py; fi
mv subhd-next.py subhd.py
launch() { nohup python -u "$1" </dev/null > /lab/browser.log 2>&1 & }
launch /lab/subhd.py
newpid=$!
for i in {1..40}; do
  if health; then echo SUBHD_BROWSER_UP; exit 0; fi
  kill -0 "$newpid" 2>/dev/null || break
  sleep .3
done
kill -TERM "$newpid" 2>/dev/null || true
wait "$newpid" || true
if [[ -f subhd-prev.py ]]; then mv subhd-prev.py subhd.py; else rm -f subhd.py; fi
launch "$previous"
echo 'SubHD startup failed, previous browser relaunched' >&2
exit 1
INSTALL
