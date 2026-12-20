"""Use the existing rootless Nexora Discover backup worker when installed."""

import json
from pathlib import Path
import pwd
import re
import stat
import subprocess
import time


POLICY = Path("/etc/nexora-apps.json")
ENTRY = Path("/usr/local/bin/nexora-apps")
ID = "immich-database"
TIMER = "nexora-immich-backup.timer"
SERVICE = "nexora-immich-backup.service"


def trusted(path, executable=False):
    for directory in path.parents:
        meta = directory.lstat()
        if meta.st_uid != 0 or not stat.S_ISDIR(meta.st_mode) or meta.st_mode & 0o022:
            raise ValueError("Unsafe Discover installation path.")
    meta = path.lstat()
    if (meta.st_uid != 0 or not stat.S_ISREG(meta.st_mode) or meta.st_mode & 0o022 or
            executable and not meta.st_mode & 0o111):
        raise ValueError("Unsafe Discover helper or policy.")
    return meta


def run_as(user, *args, timeout=5):
    return subprocess.run(
        ["/usr/bin/runuser", "-u", user.pw_name, "--", "/usr/bin/env", "-i",
         "PATH=/usr/bin", "LC_ALL=C", "TZ=UTC", f"HOME={user.pw_dir}",
         f"XDG_RUNTIME_DIR=/run/user/{user.pw_uid}",
         f"DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/{user.pw_uid}/bus", *args],
        stdin=subprocess.DEVNULL, capture_output=True, check=False, timeout=timeout)


def state():
    trusted(ENTRY, executable=True)
    if trusted(POLICY).st_size > 65_536:
        return None
    owner = json.loads(POLICY.read_text())["owner"]
    if not isinstance(owner, str) or not re.fullmatch(r"[a-z_][a-z0-9_-]{0,31}", owner) or owner == "nexora":
        return None
    user = pwd.getpwnam(owner)
    if not 1000 <= user.pw_uid < 65534 or not user.pw_dir.startswith("/") or user.pw_dir == "/":
        return None
    folder = Path(user.pw_dir) / ".local/state/nexora-apps/immich"
    result = run_as(user, "/usr/bin/head", "-c", "65537", "--", str(folder / "job.json"))
    if result.returncode or not 0 < len(result.stdout) <= 65_536:
        return None
    job = json.loads(result.stdout)
    if not isinstance(job, dict) or job.get("registered") is not True or not isinstance(job.get("config"), dict):
        return None
    return user, folder, job


def describe():
    try:
        found = state()
        if found is None:
            return None, None
        user, folder, app = found
        config = app["config"]
        if config.get("backupEnabled") is not True:
            return None, str(folder / "project")
        last = app.get("backupAt")
        last = last * 1000 if type(last) is int and 0 < last <= time.time() + 60 else None
        destination = config.get("backupPath")
        if (not isinstance(destination, str) or not destination.startswith("/") or
                len(destination) > 240 or not destination.isprintable()):
            destination = "Configured Immich backup storage"
        timer = run_as(user, "/usr/bin/systemctl", "--user", "show", TIMER,
                       "--property=ActiveState", "--property=NextElapseUSecRealtime")
        values = dict(line.split("=", 1) for line in timer.stdout.decode("utf-8", "replace").splitlines()
                      if "=" in line) if timer.returncode == 0 else {}
        calendar = None
        next_time = None
        if values.get("ActiveState") == "active":
            frequency = config.get("backupFrequency")
            if frequency in ("daily", "weekly"):
                calendar = f"{frequency.capitalize()} · Immich schedule"
            next_time = values.get("NextElapseUSecRealtime")
        return {
            "id": ID, "kind": "application", "label": "Immich PostgreSQL",
            "application": "Immich database", "source": "PostgreSQL database",
            "destination": destination, "calendar": calendar,
            "external_last_success": last, "external_next": next_time,
        }, str(folder / "project")
    except (OSError, ValueError, TypeError, KeyError, subprocess.SubprocessError):
        return None, None


def run_database(job, progress):
    found = state()
    if found is None or found[2]["config"].get("backupEnabled") is not True:
        raise ValueError("The configured Immich database backup is unavailable.")
    user, _, previous = found
    progress("backing_up")
    started = int(time.time())
    # The installed user manager owns Podman and its network and subordinate-ID
    # setup. Running Podman as a child of this restricted system unit would
    # inherit its sandbox and can fail even for a healthy rootless deployment.
    result = run_as(user, "/usr/bin/systemctl", "--user", "start", SERVICE, timeout=66 * 60)
    if result.returncode:
        raise ValueError("The rootless Immich database backup failed.")
    progress("verifying")
    after = state()
    observed = after[2].get("backupAt") if after is not None else None
    if (type(observed) is not int or not started <= observed <= time.time() + 60 or
            observed == previous.get("backupAt")):
        raise ValueError("Immich did not report a completed database backup.")
    return {"artifact": f"immich-{observed}", "bytes": None, "verified": True}
