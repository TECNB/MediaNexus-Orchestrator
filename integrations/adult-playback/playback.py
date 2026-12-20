#!/usr/bin/env python3
"""Render an isolated Compose override or audit the live Linux mount namespaces."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import sys

CLOUD = Path("/srv/media/CloudNAS")
MEDIA = CLOUD / "PikPak/Media/Adult"
JAVA = Path("/run/medianexus/adult-read")
HOST = Path("/mnt/medianexus-adult-read")
DEVICE = "medianexus-adult-read"
ROLES = ("smart", "emby", "java")


def override(names):
    if len(set(names)) != 3 or any(not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", n) for n in names):
        raise ValueError("expected three distinct Compose service names")
    services = {}
    for role, name in zip(ROLES, names):
        target = JAVA if role == "java" else MEDIA
        services[name] = {"volumes": [{"type": "bind", "source": str(HOST), "target": str(target),
                                        "read_only": True, "bind": {"create_host_path": False,
                                                                     "propagation": "rprivate"}}]}
        if role == "java":
            services[name]["environment"] = {"MEDIANEXUS_ADULT_PLAYBACK_ENABLED": "true",
                                             "MEDIANEXUS_SMARTSTRM_SYNC_CRON": "-",
                                             "MEDIANEXUS_ADULT_RCLONE_PILOT_ENABLED": "false"}
    return {"services": services}


def inspect_mounts(lines, role):
    target = {"host": HOST, "java": JAVA, "smart": MEDIA, "emby": MEDIA}[role]
    found = []
    parent = []
    for line in lines:
        fields, fs = line.split(" - ", 1)
        fields = fields.split()
        point = Path(fields[4].replace(r"\040", " "))
        options = fields[5].split(",")
        if point == CLOUD:
            parent.append((options, fields[6:]))
        if role in ("java", "host") and (point == MEDIA or MEDIA in point.parents):
            raise ValueError("unexpected overlay on CD2 write path")
        if target in point.parents:
            raise ValueError("unexpected nested playback mount")
        if point == target:
            if fields[3] != "/" or fs.split()[:2] != ["fuse.rclone", DEVICE] or "ro" not in options:
                raise ValueError("expected read-only Adult rclone root")
            found.append(fields[2])
    if len(found) != 1:
        raise ValueError("missing or stacked playback mount")
    if role != "host":
        mode = "rw" if role == "java" else "ro"
        if len(parent) != 1 or mode not in parent[0][0] or not any(v.startswith("master:") for v in parent[0][1]):
            raise ValueError("CloudNAS parent must retain original access and slave propagation")
    return found[0]


def require_cd2_target(root):
    # Docker cannot create the submount target below a read-only CloudNAS bind.
    target = root / MEDIA.relative_to("/")
    subprocess.run(["timeout", "5", "test", "-d", str(target)], check=True, timeout=7)
    if target.is_symlink():
        raise ValueError("CD2 Adult target must be a real directory")


def check(role, proc, device=None):
    current = inspect_mounts((proc / "mountinfo").read_text().splitlines(), role)
    if role in ("host", "java"):
        require_cd2_target(proc / "root")
    if device is not None and current != device:
        raise ValueError("container is bound to a different or stale rclone instance")
    target = HOST if role == "host" else JAVA if role == "java" else MEDIA
    for child in ("JAV", "Other/电报", "Other/色花堂"):
        path = proc / "root" / target.relative_to("/") / child
        subprocess.run(["timeout", "5", "test", "-d", str(path)], check=True, timeout=7)
    return current


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("render").add_argument("services", nargs=3, metavar="SERVICE")
    commands.add_parser("preflight")
    commands.add_parser("verify").add_argument("containers", nargs=3, metavar="CONTAINER")
    args = parser.parse_args()
    if args.command == "render":
        print(json.dumps(override(args.services), indent=2))
        return
    device = check("host", Path("/proc/self"))
    if args.command == "verify":
        for role, name in zip(ROLES, args.containers):
            pid = subprocess.check_output(["docker", "inspect", "--type", "container", "--format",
                                           "{{.State.Pid}}", "--", name], text=True, timeout=5).strip()
            if not pid.isdecimal() or int(pid) <= 1:
                raise ValueError("container not running")
            check(role, Path("/proc") / pid, device)
    print("Adult playback mount checks passed")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        sys.exit(f"Adult playback check failed: {error}")
