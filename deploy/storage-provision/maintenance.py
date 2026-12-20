"""Bounded Btrfs maintenance on currently mounted Nexora storage pools."""

from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import subprocess
import time

from common import StorageError
from mounting import COMPONENT, STORAGE, _fd_mount_id
from pool import _uuid


ENV = {"LC_ALL": "C", "PATH": "/usr/bin:/usr/sbin"}
COUNTERS = {"write_io_errs", "read_io_errs", "flush_io_errs", "corruption_errs", "generation_errs"}
RAID = {"raid1", "raid1c3", "raid1c4", "raid10", "raid0", "raid5", "raid6"}


def _command(*args, descriptor=None, timeout=3):
    try:
        process = subprocess.run(args, capture_output=True, check=False, timeout=timeout,
                                 pass_fds=() if descriptor is None else (descriptor,),
                                 stdin=subprocess.DEVNULL, env=ENV)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise StorageError(f"{args[0]} could not report maintenance status.") from exc
    if process.returncode or len(process.stdout) > 65536:
        raise StorageError(f"{args[0]} maintenance command failed ({process.returncode}).")
    return process.stdout.decode("utf-8", errors="replace")


def _mounts():
    raw = _command("findmnt", "--list", "--json", "--types", "btrfs", "--output", "TARGET,UUID,ID")
    try:
        rows = json.loads(raw)["filesystems"]
        if not isinstance(rows, list) or not all(isinstance(item, dict) for item in rows):
            raise ValueError
    except (TypeError, KeyError, ValueError) as exc:
        raise StorageError("Could not verify Btrfs mount identity.") from exc
    return rows


def _target(value):
    if not isinstance(value, str):
        raise StorageError("Invalid Btrfs mount target.")
    target = Path(value)
    if str(target) != value or target.parent != STORAGE or not COMPONENT.fullmatch(target.name):
        raise StorageError("Maintenance requires a direct /Storage mount.")
    return target


def _matched_mount(uuid, target):
    rows = [row for row in _mounts() if row.get("target") == str(target)]
    if len(rows) != 1 or (rows[0].get("uuid") or "").lower() != uuid:
        raise StorageError("The requested Btrfs mount changed or is unavailable.")
    return rows[0]


@contextmanager
def _anchored(uuid, target):
    initial = _matched_mount(uuid, target)
    flags = os.O_DIRECTORY | os.O_RDONLY | os.O_NOFOLLOW
    parent = os.open(STORAGE, flags)
    try:
        descriptor = os.open(target.name, flags, dir_fd=parent)
        try:
            expected = initial.get("id")
            if not str(expected).isdigit() or _fd_mount_id(descriptor) != int(expected):
                raise StorageError("The Btrfs mount changed while opening it.")
            yield descriptor, f"/proc/self/fd/{descriptor}"
        finally:
            os.close(descriptor)
    finally:
        os.close(parent)


def _raid_profile(output):
    allocations = re.findall(r"^\s*(Data|Metadata),\s*([^:]+):", output, re.M | re.I)
    profiles = {(kind.lower(), level.strip().lower()) for kind, level in allocations}
    return any(profiles == {("data", level), ("metadata", level)} for level in RAID)


def _verify_profile(descriptor, anchor):
    if not _raid_profile(_command("btrfs", "filesystem", "usage", "--raw", anchor, descriptor=descriptor)):
        raise StorageError("Maintenance requires matching Btrfs RAID profiles.")


def authorized_target(uuid, target):
    uuid = _uuid(uuid)
    target = _target(target)
    with _anchored(uuid, target) as (descriptor, anchor):
        _verify_profile(descriptor, anchor)
    return target


def _parse_scrub(output):
    fields = {}
    for line in output.splitlines():
        label, separator, value = line.lstrip().partition(":")
        if separator and label in {"Scrub started", "Status", "Bytes scrubbed", "Error summary"}:
            fields[label] = value.strip()
    status = fields.get("Status", "").lower()
    status = status if status in {"running", "finished", "aborted", "canceled", "cancelled", "interrupted"} else None
    percentage = re.search(r"\((\d{1,3})(?:\.\d+)?%\)", fields.get("Bytes scrubbed", ""))
    progress = int(percentage[1]) if percentage and int(percentage[1]) <= 100 else None
    message = fields.get("Error summary")
    started = fields.get("Scrub started")
    return status, started[:80] if started and started.isprintable() else None, progress, (
        message[:180] if message and message.isprintable() else None
    )


def _parse_device_errors(output):
    devices = {}
    for line in output.splitlines():
        found = re.fullmatch(r"\[(.+)\]\.([a-z_]+)\s+(\d{1,19})\s*", line)
        if not found or found[2] not in COUNTERS:
            continue
        counters = devices.setdefault(found[1], {})
        if found[2] in counters:
            return None
        counters[found[2]] = int(found[3])
    if not devices or any(counters.keys() != COUNTERS for counters in devices.values()):
        return None
    return {name: min(sum(device[name] for device in devices.values()), (1 << 63) - 1) for name in sorted(COUNTERS)}


def inspect_arrays():
    arrays, seen = [], set()
    deadline = time.monotonic() + 12
    try:
        mounts = _mounts()
    except StorageError:
        return arrays
    for row in mounts:
        if len(seen) == 8 or time.monotonic() >= deadline:
            break
        try:
            uuid, target = _uuid(row.get("uuid")), _target(row.get("target"))
            if uuid in seen:
                continue
            seen.add(uuid)
            with _anchored(uuid, target) as (descriptor, anchor):
                _verify_profile(descriptor, anchor)
                try:
                    status, started, progress, summary = _parse_scrub(
                        _command("btrfs", "scrub", "status", anchor, descriptor=descriptor))
                except StorageError:
                    status, started, progress, summary = None, None, None, None
                try:
                    errors = _parse_device_errors(_command("btrfs", "device", "stats", anchor, descriptor=descriptor))
                except StorageError:
                    errors = None
                arrays.append({"uuid": uuid, "target": str(target), "status": status, "started": started,
                               "progress": progress, "error_summary": summary, "device_errors": errors})
        except (OSError, StorageError):
            continue
    return arrays


def scrub(uuid, target, action):
    uuid = _uuid(uuid)
    with _anchored(uuid, _target(target)) as (descriptor, anchor):
        _verify_profile(descriptor, anchor)
        if action == "start":
            _command("btrfs", "scrub", "start", "-r", "-B", anchor, descriptor=descriptor, timeout=None)
        elif action == "cancel":
            _command("btrfs", "scrub", "cancel", anchor, descriptor=descriptor)
        else:
            raise StorageError("Unknown Btrfs scrub action.")
