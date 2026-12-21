"""Host-only Drive Protection. There is no HTTP write path or synthetic input mode."""

from collections import Counter
from contextlib import contextmanager
import fcntl
import grp
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
from policy import admin_action, consume_shutdown, eligible_shutdown, evaluate, initial_state


STATE = Path("/var/lib/nexora-drive-protection")
RUNTIME = Path("/run/nexora-drive-protection")
EVIDENCE = Path("/run/nexora-smart/evidence")
BLOCK = Path("/sys/class/block")
ENV = {"PATH": "/usr/bin", "LC_ALL": "C.UTF-8"}
DISK = re.compile(r"sd[a-z]+|hd[a-z]+|nvme[0-9]+n[0-9]+|mmcblk[0-9]+|vd[a-z]+|xvd[a-z]+")
IDENTIFIER = re.compile(r"[0-9a-f]{16,64}")
UUID = re.compile(r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
ERRORS = {"write_io_errs", "read_io_errs", "flush_io_errs", "corruption_errs", "generation_errs"}
LOCKS = ("/run/nexora-storage.lock", "/run/nexora-deploy.lock", "/run/nexora-update.lock",
         "/run/nexora-update-admission.lock", "/run/nexora-backup-ops/operation.lock",
         "/var/lib/nexora-backup-jobs/operation.lock", "/run/nexora-backup-ops/admission.lock",
         "/run/nexora-backup-ops/schedule.lock")
STATE_LIMIT = 2_000_000
REPORT_LIMIT = 256_000


def text(value, limit=128):
    return "".join(c for c in str(value) if c.isprintable())[:limit]


def safe_dir(path, mode, gid):
    path.mkdir(mode=mode, exist_ok=True)
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o022:
        raise ValueError("Unsafe Drive Protection directory.")
    os.chown(path, 0, gid)
    path.chmod(mode)


def root_json(path, limit):
    fd = os.open(path, os.O_RDONLY | os.O_CLOEXEC | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or info.st_nlink != 1 or info.st_mode & 0o077:
            raise ValueError("Unsafe private Drive Protection record.")
        content = stream.read(limit + 1)
    if len(content) > limit:
        raise ValueError("Drive Protection record exceeded its size limit.")
    value = json.loads(content)
    if not isinstance(value, dict):
        raise ValueError("Invalid Drive Protection record.")
    return value


def atomic(path, value, limit, gid=0, mode=0o600):
    content = json.dumps(value, ensure_ascii=True, allow_nan=False, separators=(",", ":")).encode()
    if len(content) > limit:
        raise ValueError("Drive Protection record exceeded its size limit.")
    fd, temp = tempfile.mkstemp(dir=path.parent, prefix=".protection-")
    try:
        with os.fdopen(fd, "wb") as stream:
            os.fchown(stream.fileno(), 0, gid)
            os.fchmod(stream.fileno(), mode)
            stream.write(content)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temp, path)
        directory = os.open(path.parent, os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        Path(temp).unlink(missing_ok=True)


@contextmanager
def locked_state():
    gid = grp.getgrnam("nexora").gr_gid
    safe_dir(STATE, 0o700, 0)
    safe_dir(RUNTIME, 0o750, gid)
    fd = os.open(STATE / "state.lock", os.O_NOFOLLOW | os.O_CLOEXEC | os.O_CREAT | os.O_RDWR, 0o600)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX)
        try:
            state = root_json(STATE / "state.json", STATE_LIMIT)
        except FileNotFoundError:
            state = initial_state()
        yield state, gid
    finally:
        os.close(fd)


def records(value):
    return value.values() if isinstance(value, dict) else value


def publish(state, gid):
    public_device = ("id", "name", "drive", "storage", "temperature_celsius", "risk",
                     "present", "reason", "condition", "detail", "inventory_serial")
    public_incident = ("id", "device_id", "drive", "storage", "risk", "condition", "detail", "first_seen",
                       "acknowledged", "shutdown_at", "shutdown_state", "active", "shutdown_reason", "revision",
                       "shutdown_history")
    known = sorted(records(state["devices"]), key=lambda item: item.get("present", False), reverse=True)
    devices = [{key: row[key] for key in public_device if key in row}
               for row in (known + state.get("unidentified", []))[:128]]
    ordered = sorted(records(state["incidents"]), key=lambda row: (row.get("active", False),
                     row.get("shutdown_at") is not None, row.get("first_seen", 0)), reverse=True)
    incidents = [{key: row[key] for key in public_incident if key in row} for row in ordered[:128]]
    report = {"version": 1, "enabled": state["enabled"], "observed_at": state.get("observed_at", 0),
              "countdown_seconds": 120, "incidents": incidents, "devices": devices}
    atomic(RUNTIME / "status.json", report, REPORT_LIMIT, gid, 0o640)


def save(state, gid):
    atomic(STATE / "state.json", state, STATE_LIMIT)
    publish(state, gid)


def command(*args, timeout=4):
    output = subprocess.run(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                            env=ENV, cwd="/", timeout=timeout, check=True).stdout
    if len(output) > REPORT_LIMIT:
        raise ValueError("Host inventory response is too large.")
    return output.decode("utf-8", errors="strict").strip()


def related_devices(name, seen=frozenset()):
    if name in seen or len(seen) > 10:
        return set()
    if DISK.fullmatch(name):
        return {name}
    try:
        block = (BLOCK / name).resolve(strict=True)
        if (block / "partition").is_file():
            return related_devices(block.parent.name, seen | {name})
        return set().union(*(related_devices(item.name, seen | {name}) for item in (block / "slaves").iterdir()))
    except OSError:
        return set()


def btrfs_counters(value, expected):
    if value.get("__header", {}).get("version") != "1":
        return {}
    result = {}
    for row in value.get("device-stats", ()):
        path = Path(row.get("device", ""))
        if path.parent != Path("/dev") or path.name not in expected:
            continue
        if row.get("devid") in result:
            raise ValueError("Duplicate Btrfs device statistics.")
        counters = {key: row[key] for key in ERRORS
                    if type(row.get(key)) is int and 0 <= row[key] <= 2**64-1}
        result[row.get("devid")] = (path.name, counters)
    return result


def storage_metadata():
    roles = {}
    counters = {}
    try:
        mounts = json.loads(command("/usr/bin/findmnt", "--kernel", "--list", "--json",
                                    "--output", "TARGET,SOURCE,FSTYPE,UUID,LABEL,MAJ:MIN"))["filesystems"]
    except (OSError, ValueError, KeyError, subprocess.SubprocessError):
        return roles, counters
    if not isinstance(mounts, list) or len(mounts) > 4096:
        return roles, counters
    groups = {}
    for mount in mounts:
        target, fsid, source = (mount.get(key) or "" for key in ("target", "uuid", "source"))
        if target == "/":
            label = "OS Drive"
        elif target.startswith("/Storage/") and target.count("/") == 2:
            label = text(mount.get("label") or Path(target).name)
        else:
            label = None
        if mount.get("fstype") == "btrfs" and UUID.fullmatch(fsid):
            if target.startswith("/") and target not in groups.get(fsid, {}):
                groups.setdefault(fsid, {})[target] = label or text(mount.get("label") or "")
        elif label is not None:
            number = mount.get("maj:min") or ""
            if re.fullmatch(r"[0-9]+:[0-9]+", number):
                try:
                    source = "/dev/" + (Path("/sys/dev/block") / number).resolve(strict=True).name
                except OSError:
                    pass
            if source.startswith("/dev/"):
                for disk in related_devices(Path(source).name):
                    roles.setdefault(disk, set()).add(label)
    for fsid, targets in list(groups.items())[:32]:
        sys_devices = Path("/sys/fs/btrfs") / fsid / "devices"
        try:
            expected = {path.name for path in sys_devices.iterdir()}
        except OSError:
            continue
        if not expected or len(expected) > 128:
            continue
        for node in expected:
            for disk in related_devices(node):
                roles.setdefault(disk, set()).update(filter(None, targets.values()))
        target = min(targets, key=lambda value: (value.count("/"), len(value), value))
        try:
            rows = btrfs_counters(json.loads(command("/usr/bin/btrfs", "--format", "json", "device",
                                                      "stats", "--", target, timeout=2)), expected)
        except (OSError, ValueError, TypeError, AttributeError, subprocess.SubprocessError):
            continue
        for devid, (node, values) in rows.items():
            if type(devid) is not int or devid <= 0:
                continue
            for disk in related_devices(node):
                # Include the filesystem and device slot so reset/reformat cannot look like a new error.
                row = counters.setdefault(disk, {})
                for key, value in values.items():
                    row[key] = row.get(key, 0) + value
    return roles, counters


def observations(now):
    present = {path.name for path in BLOCK.iterdir() if DISK.fullmatch(path.name)}
    if len(present) > 128:
        raise ValueError("Drive inventory exceeded its safe review limit.")
    roles, counters = storage_metadata()
    rows = []
    unidentified = {}
    for name in sorted(present):
        fallback = {"name": name, "drive": name, "risk": "unknown", "present": True,
                    "storage": sorted(roles.get(name, ())), "reason": "identity_unverified"}
        try:
            model = (BLOCK / name / "device/model").read_text().strip()
            if model:
                fallback["drive"] = text(model)
        except OSError:
            pass
        unidentified[name] = fallback
        try:
            seq_path = BLOCK / name / "diskseq"
            seq = seq_path.read_text().strip()
            if not seq.isdecimal() or not 1 <= len(seq) <= 20:
                continue
            row = root_json(EVIDENCE / (seq + ".json"), 16_384)
            if (row.get("name") != name or row.get("diskseq") != seq or seq != seq_path.read_text().strip()
                    or type(row.get("sampled_at")) is not int or not 0 <= now - row["sampled_at"] <= 900
                    or not IDENTIFIER.fullmatch(row.get("identity") or "")):
                continue
        except (OSError, ValueError):
            continue
        row["model"] = text(row.get("model") or fallback["drive"])
        row["storage"] = fallback["storage"]
        row["btrfs_errors"] = counters.get(name, {})
        row["btrfs_sampled_at"] = now
        rows.append(row)
    counts = Counter(row["identity"] for row in rows)
    verified = [row for row in rows if counts[row["identity"]] == 1]
    for row in verified:
        unidentified.pop(row["name"], None)
    return verified, present, list(unidentified.values())


def timebase():
    return (int(time.time()), Path("/proc/sys/kernel/random/boot_id").read_text().strip(),
            int(time.clock_gettime(time.CLOCK_BOOTTIME)))


def inspect(state, now, boot, uptime):
    rows, present, unidentified = observations(now)
    evaluate(state, rows, now, boot, uptime, present_names=present)
    known_names = {device["name"] for device in state["devices"].values() if device.get("present")}
    state["unidentified"] = [
        {**item, "id": hashlib.sha256(f"unknown:{boot}:{item['name']}".encode()).hexdigest()}
        for item in unidentified if item["name"] not in known_names
    ]
    state["observed_at"] = now


@contextmanager
def hold_maintenance_locks():
    held = []
    try:
        for name in LOCKS:
            try:
                fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
            except FileNotFoundError:
                continue
            held.append(fd)
            info = os.fstat(fd)
            if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o022:
                raise ValueError("Maintenance state could not be verified.")
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield
    finally:
        for fd in reversed(held):
            os.close(fd)


def blocking_reason():
    login = ("/usr/bin/busctl", "--system", "get-property", "org.freedesktop.login1",
             "/org/freedesktop/login1", "org.freedesktop.login1.Manager")
    preparing = command(*login, "PreparingForShutdown")
    if preparing != "b false":
        return "A shutdown is already pending or its state is unknown."
    flag, _, blocked = command(*login, "BlockInhibited").partition(" ")
    if flag != "s" or not isinstance(kinds := json.loads(blocked), str):
        return "Shutdown inhibitors could not be verified."
    if "shutdown" in kinds.split(":"):
        return "A system shutdown inhibitor is active."
    if os.path.lexists("/var/lib/pacman/db.lck"):
        return "An operating system package operation is active."
    md = Path("/proc/mdstat")
    if md.exists() and re.search(r"(?:resync|recovery|reshape|check|repair)\s*=", md.read_text()):
        return "RAID maintenance is active."
    units = json.loads(command("/usr/bin/systemctl", "--no-pager", "--no-ask-password", "list-units",
                               "--type=service", "--state=active,activating", "--output=json"))
    if not isinstance(units, list):
        return "Active system services could not be verified."
    maintenance = ("backup", "restic", "borg", "snapper", "pacman", "nexora-system-update",
                   "storage-provision@", "storage-scrub", "btrfs-scrub", "btrfs-balance")
    if any(row.get("sub") != "exited" and any(label in row.get("unit", "").lower() for label in maintenance)
           for row in units):
        return "A backup, upgrade, or storage operation is active."
    return None


def dispatch(state, gid, now, boot, uptime):
    incident = eligible_shutdown(state, now, boot, uptime)
    if incident is None:
        return
    try:
        with hold_maintenance_locks():
            reason = blocking_reason()
            if reason:
                incident["shutdown_state"] = "deferred"
                incident["shutdown_reason"] = reason
                return
            # Persist the attempt before requesting shutdown. A crash or lost response cannot schedule it twice.
            consume_shutdown(state, incident, now)
            save(state, gid)
            try:
                command("/usr/bin/systemctl", "--no-ask-password", "--check-inhibitors=yes", "poweroff")
            except (OSError, ValueError, subprocess.SubprocessError):
                incident["shutdown_state"] = "dispatch_unconfirmed"
                incident["shutdown_reason"] = "Systemd did not confirm a shutdown request."
            else:
                incident["shutdown_state"] = "requested"
                incident.pop("shutdown_reason", None)
            incident["shutdown_history"][-1]["status"] = incident["shutdown_state"]
    except (OSError, ValueError, subprocess.SubprocessError):
        if incident.get("shutdown_state") not in ("dispatching", "requested", "dispatch_unconfirmed"):
            incident["shutdown_state"] = "deferred"
            incident["shutdown_reason"] = "The maintenance state could not be verified."
        else:
            raise


def publish_alerts(state, gid):
    alerts = []
    for incident in state["incidents"].values():
        if not incident.get("active") or incident.get("acknowledged"):
            continue
        key = str(incident.get("revision", 1)) + (":scheduled" if incident.get("shutdown_at") else "")
        if incident.get("logged_alert") != key:
            incident["logged_alert"] = key
            alerts.append(incident)
    save(state, gid)
    for incident in alerts:
        schedule = f" | shutdown scheduled at {incident['shutdown_at']}" if incident.get("shutdown_at") else ""
        print(f"drive protection | {text(incident['risk'])} | {text(incident['drive'])} | "
              f"{text(incident['detail'])}{schedule}", flush=True)


def main(args):
    if os.geteuid() != 0:
        raise ValueError("Local administrator authorization is required.")
    os.umask(0o077)
    now, boot, uptime = timebase()
    with locked_state() as (state, gid):
        if args == ["monitor"] or args == ["shutdown"]:
            if args == ["shutdown"] and not state["enabled"]:
                return
            inspect(state, now, boot, uptime)
            # Publish and log the warning before any eligible shutdown request.
            publish_alerts(state, gid)
            if args == ["shutdown"]:
                dispatch(state, gid, now, boot, uptime)
                save(state, gid)
            return
        if not args or args[0] != "control" or len(args) not in (2, 3):
            raise ValueError("Unsupported Drive Protection operation.")
        action, incident = args[1], args[2] if len(args) == 3 else None
        if not (action in ("enable", "disable") and incident is None or
                action in ("acknowledge", "restore") and incident and IDENTIFIER.fullmatch(incident)):
            raise ValueError("Invalid Drive Protection control.")
        admin_action(state, action, incident, now)
        save(state, gid)
    print('{"ok":true}')


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except (OSError, RuntimeError, ValueError, TypeError, KeyError, LookupError, subprocess.SubprocessError) as exc:
        sys.exit("Drive Protection stopped: " + text(exc, 200))
