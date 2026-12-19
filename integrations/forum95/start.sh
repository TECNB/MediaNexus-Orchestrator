#!/bin/bash
set -eu
umask 077
export DISPLAY=:91 HOME=/home/pwuser
rm -f /tmp/.X91-lock /tmp/.X11-unix/X91
Xtigervnc :91 -geometry 1600x960 -depth 24 -rfbport 5901 -localhost yes -SecurityTypes None -nolisten tcp >/dev/null 2>&1 &
vnc=$!
sleep 1
kill -0 "$vnc"
openbox >/dev/null 2>&1 &
private=$(python3 -c 'import ipaddress,os,subprocess;net=ipaddress.ip_network(os.environ["PRIVATE_SUBNET"]);print(next(ip for ip in subprocess.check_output(["hostname","-I"],text=True).split() if ipaddress.ip_address(ip) in net))')
websockify --web=/usr/share/novnc "$private:6080" 127.0.0.1:5901 >/dev/null 2>&1 &
profile="$HOME/.config/google-chrome-for-testing"
rm -f "$profile/SingletonLock" "$profile/SingletonCookie" "$profile/SingletonSocket"
mkdir -p /dev/shm/forum95-downloads
if [ ! -e "$HOME/Downloads" ] && [ ! -L "$HOME/Downloads" ]; then
  ln -s /dev/shm/forum95-downloads "$HOME/Downloads"
fi
exec python3 -B /opt/forum95/browser.py
