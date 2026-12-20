#!/usr/bin/python3 -I
"""Collect root snapshot metadata for the unprivileged Nexora API."""

import csv
import datetime as dt
import grp
import io
import json
import os
import pathlib
import re
import selectors
import stat
import subprocess
import tempfile
import time

REPORT_DIR = pathlib.Path("/run/nexora-backup")
ENV = {"PATH": "/usr/bin", "LC_ALL": "C.UTF-8", "TZ": "UTC"}
CONFIG_NAME = re.compile(r"^[a-zA-Z0-9_][a-zA-Z0-9_-]{0,63}$")
SETTING_KEYS = frozenset({
    "SUBVOLUME", "FSTYPE", "TIMELINE_CREATE", "TIMELINE_CLEANUP", "NUMBER_CLEANUP",
    "NUMBER_LIMIT", "NUMBER_LIMIT_IMPORTANT", "TIMELINE_LIMIT_HOURLY",
    "TIMELINE_LIMIT_DAILY", "TIMELINE_LIMIT_WEEKLY", "TIMELINE_LIMIT_MONTHLY",
    "TIMELINE_LIMIT_QUARTERLY", "TIMELINE_LIMIT_YEARLY", "SPACE_LIMIT", "FREE_LIMIT", "QGROUP",
})
SYSTEM_PATHS = ("/boot", "/efi", "/var", "/home", "/usr", "/etc", "/opt", "/srv", "/Storage", "/mnt")
MAX_REPLY = 2 * 1024 * 1024


class Unavailable(Exception):
    pass


def command(*args):
    deadline = time.monotonic() + 6
    with subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, env=ENV) as child:
        try:
            data = bytearray()
            with selectors.DefaultSelector() as selector:
                selector.register(child.stdout, selectors.EVENT_READ)
                while True:
                    remaining = deadline - time.monotonic()
                    if remaining <= 0 or not selector.select(remaining):
                        raise Unavailable("Command timed out.")
                    block = os.read(child.stdout.fileno(), min(65536, MAX_REPLY + 1 - len(data)))
                    if not block:
                        break
                    data.extend(block)
                    if len(data) > MAX_REPLY:
                        raise Unavailable("Command output exceeded its limit.")
            if child.wait(timeout=max(deadline - time.monotonic(), 0.02)):
                raise Unavailable("Command failed.")
            return data.decode("utf-8", "strict")
        except (subprocess.TimeoutExpired, UnicodeError) as exc:
            raise Unavailable("Command output was unavailable.") from exc
        finally:
            if child.poll() is None:
                child.kill()


def text(value, limit=300):
    if not isinstance(value, str):
        return None
    clean = "".join(char if char.isprintable() else " " for char in value).strip()
    return clean.encode("utf-8")[:limit].decode("utf-8", "ignore") or None


def integer(value):
    if isinstance(value, str) and re.fullmatch(r"[0-9]{1,19}", value):
        value = int(value)
    return value if type(value) is int and 0 <= value <= 9223372036854775807 else None


def snapshot_flag(value):
    if value in {"yes", "true", "1"}:
        return True
    if value in {"no", "false", "0"}:
        return False
    return None


def stamp(value):
    if not value:
        return None
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M:%S%z", "%a %Y-%m-%d %H:%M:%S %Z"):
        try:
            date = dt.datetime.strptime(value, fmt)
            return int((date if date.tzinfo else date.replace(tzinfo=dt.timezone.utc)).timestamp() * 1000)
        except (ValueError, OverflowError):
            continue
    return None


def below(path, anchor):
    return path == anchor or path.startswith(anchor.rstrip("/") + "/")


def mounts(run, filesystem_stat):
    data = json.loads(run("/usr/bin/findmnt", "--list", "--json", "--output", "TARGET,FSTYPE,FSROOT,UUID,OPTIONS"))
    rows = data["filesystems"]
    match = [row for row in rows if row.get("target") == "/"]
    if len(match) != 1 or not match[0].get("fstype"):
        raise Unavailable("The root mount could not be identified.")
    source = match[0]
    options = dict(token.split("=", 1) for token in (source.get("options") or "").split(",")
                   if "=" in token)
    space = filesystem_stat("/")
    root = {
        "filesystem": text(source.get("fstype")),
        "mount_point": "/",
        "uuid": text(source.get("uuid")),
        "subvolume": text(source.get("fsroot")) if source["fstype"] == "btrfs" else None,
        "subvolume_id": integer(options.get("subvolid")),
        "free_bytes": space.f_frsize * space.f_bavail,
    }
    coverage = {}
    for row in rows:
        path = text(row.get("target"))
        if path and any(below(path, prefix) for prefix in SYSTEM_PATHS):
            coverage[path] = {
                "mount_point": path, "filesystem": text(row.get("fstype")),
                "subvolume": text(row.get("fsroot")), "kind": "mount",
            }
    if root["filesystem"] == "btrfs" and root["subvolume"]:
        try:
            for line in run("/usr/bin/btrfs", "subvolume", "list", "-o", "/").splitlines():
                match = re.fullmatch(r"ID \d+ gen \d+ top level \d+ path (.*)", line)
                if match:
                    path = "/" + match.group(1).removeprefix("<FS_TREE>/").lstrip("/")
                    relative = path.removeprefix(root["subvolume"].rstrip("/"))
                    if path != root["subvolume"] and below(path, root["subvolume"]) and \
                            not below(relative, "/.snapshots") and relative not in coverage:
                        coverage[relative] = {"mount_point": relative, "filesystem": "btrfs",
                                              "subvolume": path, "kind": "nested_subvolume"}
        except (OSError, Unavailable):
            pass
    return root, sorted(coverage.values(), key=lambda row: row["mount_point"])[:250]


def snapper_rows(run, *args):
    data = run("/usr/bin/snapper", "--utc", "--csvout", *args)
    reader = csv.DictReader(io.StringIO(data), strict=True)
    if not reader.fieldnames:
        raise Unavailable("Snapper metadata was malformed.")
    return reader


def snapshots(rows):
    results = []
    seen = set()
    for row in rows:
        identifier = integer(row.get("number"))
        if identifier == 0:
            continue
        kind = row.get("type")
        if identifier is None or identifier in seen or kind not in {"single", "pre", "post"}:
            raise Unavailable("Snapper returned invalid snapshot metadata.")
        seen.add(identifier)
        cleanup = text(row.get("cleanup"))
        tags = set((row.get("userdata") or "").split(","))
        classification = (
            "pre_update" if kind == "pre" and "nexora=update" in tags else
            "post_update" if kind == "post" and "nexora=update" in tags else
            "important" if "important=yes" in tags else
            "automatic" if cleanup == "timeline" else
            "manual" if kind == "single" and "nexora=manual" in tags and cleanup == "number" else
            "permanent" if kind == "single" and cleanup is None else "unknown"
        )
        results.append({
            "id": identifier, "description": text(row.get("description")),
            "type": kind, "classification": classification, "cleanup": cleanup,
            "created_at_ms": stamp(row.get("date")), "exclusive_bytes": integer(row.get("used-space")),
            "pre_id": integer(row.get("pre-number")), "active": snapshot_flag(row.get("active")),
            "default": snapshot_flag(row.get("default")),
        })
    return sorted(results, key=lambda entry: (entry["created_at_ms"] or 0, entry["id"]), reverse=True)


def properties(run, unit, *keys):
    try:
        data = run("/usr/bin/systemctl", "--system", "--no-pager", "--no-ask-password", "show",
                   *(f"--property={key}" for key in keys), unit)
        values = dict(line.split("=", 1) for line in data.splitlines() if "=" in line)
        return values if values.get("LoadState") == "loaded" else {}
    except (Unavailable, OSError):
        return {}


def effective_schedule(settings, switches, timer):
    values = [settings.get(switch) for switch in switches]
    if values and all(value == "no" for value in values):
        return False
    if "yes" not in values or not timer:
        return None
    if timer.get("ActiveState") == "active":
        return True
    # An inactive timer does not rule out an existing cron schedule.
    return None


def collect(run=command, filesystem_stat=os.statvfs):
    report = dict.fromkeys(("root", "config", "automatic_snapshots", "automatic_cleanup",
                            "next_snapshot_ms", "last_attempt_ms", "last_success_ms",
                            "exclusive_bytes", "timeline_service", "cleanup_service", "error",
                            "snapshot_count", "quota_accounting"))
    report.update(generated_at_ms=time.time_ns() // 1_000_000, status="not_configured",
                  coverage=[], snapshots=[], settings={}, snapshots_truncated=False)
    try:
        report["root"], report["coverage"] = mounts(run, filesystem_stat)
        if report["root"]["filesystem"] != "btrfs":
            report["status"] = "unsupported"
            return report
        try:
            configs = snapper_rows(run, "list-configs", "--columns", "config,subvolume")
        except FileNotFoundError:
            return report
        root_configs = [row.get("config") for row in configs if row.get("subvolume") == "/"]
        if not root_configs:
            return report
        if len(root_configs) != 1 or not CONFIG_NAME.fullmatch(root_configs[0] or ""):
            raise Unavailable("The root Snapper configuration is ambiguous.")
        name = report["config"] = root_configs[0]
        config_rows = snapper_rows(run, "--config", name, "get-config", "--columns", "key,value")
        settings = {row["key"]: text(row["value"], 80) or "" for row in config_rows
                    if row.get("key") in SETTING_KEYS and row.get("value") is not None}
        if settings.get("SUBVOLUME") != "/" or settings.get("FSTYPE") != "btrfs":
            raise Unavailable("The Snapper configuration does not match the Btrfs root.")
        report["settings"] = settings
        rows = snapper_rows(run, "--config", name, "list")
        history = snapshots(rows)
        report["snapshots"] = history[:1000]
        report["snapshots_truncated"] = len(history) > 1000
        report["snapshot_count"] = len(history)
        report["last_success_ms"] = max((row["created_at_ms"] or 0 for row in history), default=0) or None
        if history and all(row["exclusive_bytes"] is not None for row in history):
            report["quota_accounting"] = True
            report["exclusive_bytes"] = integer(sum(row["exclusive_bytes"] for row in history))
        for action, switches in (("timeline", ("TIMELINE_CREATE",)),
                                 ("cleanup", ("TIMELINE_CLEANUP", "NUMBER_CLEANUP"))):
            timer = properties(run, f"snapper-{action}.timer", "LoadState", "ActiveState",
                               "NextElapseUSecRealtime")
            automatic = effective_schedule(settings, switches, timer)
            if action == "timeline" and automatic is True:
                report["next_snapshot_ms"] = stamp(timer.get("NextElapseUSecRealtime"))
            report["automatic_snapshots" if action == "timeline" else "automatic_cleanup"] = automatic
            service = properties(run, f"snapper-{action}.service", "LoadState", "ActiveState", "Result")
            if service and automatic is True:
                state = service.get("ActiveState")
                result = service.get("Result")
                report[f"{action}_service"] = ("running" if state in {"active", "activating"} else
                                                  "failed" if state == "failed" or result not in {"success", None}
                                                  else None)
        report["status"] = (
            "failed" if "failed" in (report["timeline_service"], report["cleanup_service"]) else
            "snapshot_running" if report["timeline_service"] == "running" else
            "cleanup_running" if report["cleanup_service"] == "running" else
            "active" if report["automatic_snapshots"] is True else
            "disabled" if report["automatic_snapshots"] is False else "schedule_unverified"
        )
    except Unavailable as failure:
        report.update(status="failed", error=str(failure))
    except (KeyError, ValueError, TypeError, OSError, csv.Error):
        report.update(status="failed", error="Root snapshot metadata could not be read.")
    return report


def publish(report):
    gid = grp.getgrnam("nexora").gr_gid
    directory = os.open(REPORT_DIR, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        info = os.fstat(directory)
        if info.st_uid != 0 or stat.S_IMODE(info.st_mode) & 0o022:
            raise Unavailable("Invalid status directory ownership or mode.")
        os.fchown(directory, 0, gid)
        os.fchmod(directory, 0o750)
        with tempfile.NamedTemporaryFile(mode="w", dir=REPORT_DIR, prefix=".status-",
                                         encoding="utf-8", delete=False) as handle:
            name = pathlib.Path(handle.name).name
            try:
                os.fchown(handle.fileno(), 0, gid)
                os.fchmod(handle.fileno(), 0o640)
                json.dump(report, handle, ensure_ascii=False, separators=(",", ":"))
                handle.flush()
                os.fsync(handle.fileno())
                os.replace(name, "status.json", src_dir_fd=directory, dst_dir_fd=directory)
            finally:
                try:
                    os.unlink(name, dir_fd=directory)
                except FileNotFoundError:
                    pass
    finally:
        os.close(directory)


if __name__ == "__main__":
    publish(collect())
