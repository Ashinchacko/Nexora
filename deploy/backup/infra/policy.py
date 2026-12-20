#!/usr/bin/python -I
"""Interactive provisioning for explicitly authorized backup jobs."""

import contextlib
import fcntl
import json
import os
from pathlib import Path
import re
import secrets
import stat
import subprocess
import sys
import tempfile

# Python isolated mode omits the entry point directory from its import path.
_module_dir = str(Path(__file__).resolve().parent)
if _module_dir not in sys.path:
    sys.path.insert(0, _module_dir)

from scope import is_root_job


POLICY = Path("/etc/nexora/backup-jobs.json")
UNITS = Path("/etc/systemd/system")
MAX_JOBS = 24
IDENTIFIER = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?")
CALENDAR = re.compile(r"[A-Za-z0-9:*.,/~ -]{1,100}", re.ASCII)
TARGET_FILESYSTEMS = {"btrfs"}


class PolicyError(Exception):
    pass


def checked_call(*args):
    result = subprocess.run(args, text=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                            stdin=subprocess.DEVNULL, timeout=20, check=False,
                            env={"PATH": "/usr/bin", "LC_ALL": "C"})
    if result.returncode or len(result.stdout) > 1024 * 1024:
        raise PolicyError("Could not verify the requested operation.")
    return result.stdout


def path_text(value):
    if not value.startswith("/") or len(os.fsencode(value)) > 2048 or any(not ch.isprintable() for ch in value):
        raise PolicyError("Enter a valid absolute path.")
    clean = str(Path(value))
    if value != clean or any(part in {".", ".."} for part in value.split("/")) or os.path.realpath(value) != value:
        raise PolicyError("Use a canonical path without symbolic links.")
    return clean


def inventory(rows):
    """Filter real mounted data filesystems. One filesystem can supply many entries."""
    visible = []
    targets = set()
    for raw in rows:
        target = raw.get("target") or ""
        kind = raw.get("fstype")
        uuid = raw.get("uuid")
        root = raw.get("fsroot")
        try:
            path_text(target)
        except PolicyError:
            continue
        if (kind not in TARGET_FILESYSTEMS or not uuid or not root or target in targets
                or not re.fullmatch(r"[A-Za-z0-9-]{1,80}", uuid)
                or any(not ch.isprintable() for ch in root)
                or target.startswith(("/proc/", "/sys/", "/dev/", "/run/credentials/"))):
            continue
        targets.add(target)
        visible.append({"mount": target, "source": raw.get("source"), "label": raw.get("label"),
                        "device": raw.get("maj:min"), "read_only": "rw" not in (raw.get("options") or "").split(","),
                        "identity": {"uuid": uuid.lower(), "fstype": kind, "fsroot": root}})
    return sorted(visible, key=lambda item: (item["mount"] != "/", item["mount"]))[:200]


def read_mounts():
    data = json.loads(checked_call("/usr/bin/findmnt", "--kernel", "--list", "--json", "--output",
                                  "TARGET,SOURCE,LABEL,FSTYPE,UUID,FSROOT,OPTIONS,MAJ:MIN"))
    return inventory(data["filesystems"])


def validate_destination(destination, mounts, current):
    path_text(destination)
    source = next((row for row in mounts if row["mount"] == "/"), None)
    target = next((row for row in mounts if row["mount"] == destination), None)
    if source is None or source["identity"]["fstype"] != "btrfs":
        raise PolicyError("Independent System Backup requires a Btrfs root filesystem.")
    if (target is None or target["read_only"] or target["mount"] == "/"
            or target["identity"]["fstype"] != "btrfs" or target["identity"]["fsroot"] != "/"
            or target["identity"]["uuid"] == source["identity"]["uuid"]):
        raise PolicyError("Select a distinct writable, top-level Btrfs mount.")
    if any(job.get("destination_identity", {}).get("uuid") == target["identity"]["uuid"]
           for job in current if isinstance(job.get("destination_identity"), dict)):
        raise PolicyError("This filesystem is already referenced by backup policy. Select a separate destination.")
    return source, target


def confirm(message):
    return input(f"{message} [y/N] ").strip().lower() in {"y", "yes"}


def choose_mount(rows, current):
    candidates = [row for row in rows if row["mount"] != "/" and not row["read_only"]]
    choices = []
    for row in candidates:
        try:
            validate_destination(row["mount"], rows, current)
        except PolicyError:
            continue
        choices.append(row)
    if not choices:
        raise PolicyError("No suitable destination is mounted.")
    for index, row in enumerate(choices, 1):
        print(f"{index}. {row['mount']} · {row['identity']['fstype']}")
    raw = input("Destination number: ").strip()
    if not raw.isdecimal() or not 1 <= int(raw) <= len(choices):
        raise PolicyError("Invalid destination selection.")
    return choices[int(raw) - 1]["mount"]


def calendar_value(value, validate=checked_call):
    value = value.strip()
    if not CALENDAR.fullmatch(value):
        raise PolicyError("Unsupported calendar text.")
    validate("/usr/bin/systemd-analyze", "calendar", "--iterations=1", value)
    return value


def schedule():
    print("1. Every 30 min  2. Hourly  3. Every 6h  4. Every 12h  5. Daily")
    print("6. Weekly  7. Monthly  8. Custom systemd calendar  9. Manual only")
    selection = input("Independent System Backup schedule [9]: ").strip() or "9"
    if selection == "9":
        return None
    definitions = {"1": "*-*-* *:00,30:00", "2": "hourly", "3": "*-*-* 00,06,12,18:00:00",
                   "4": "*-*-* 00,12:00:00", "6": "weekly", "7": "monthly"}
    if selection == "5":
        moment = input("Local time [02:00]: ").strip() or "02:00"
        if not re.fullmatch(r"(?:[01][0-9]|2[0-3]):[0-5][0-9]", moment):
            raise PolicyError("Enter the time as HH:MM.")
        return calendar_value(f"*-*-* {moment}:00")
    if selection == "8":
        return calendar_value(input("Systemd OnCalendar expression: "))
    if selection not in definitions:
        raise PolicyError("Invalid schedule selection.")
    return calendar_value(definitions[selection])


def protected_file(path, private=False):
    info = path.lstat()
    if info.st_uid != 0 or not stat.S_ISREG(info.st_mode) or info.st_mode & (0o077 if private else 0o022):
        raise PolicyError(f"The root-owned file is unsafe: {path.name}")
    return info



def read_policy():
    try:
        info = protected_file(POLICY, private=True)
        if info.st_size > 131_072:
            raise PolicyError("The backup policy exceeds the supported size.")
        policy = json.loads(POLICY.read_text())
    except FileNotFoundError:
        return None
    jobs = policy.get("jobs") if isinstance(policy, dict) else None
    if not isinstance(jobs, list) or policy.get("version") != 1 or len(jobs) > MAX_JOBS:
        raise PolicyError("The existing backup policy cannot be read. It was preserved.")
    keys = set()
    for job in jobs:
        key = job.get("id", "") if isinstance(job, dict) else None
        if not isinstance(key, str) or not IDENTIFIER.fullmatch(key) or key in keys:
            raise PolicyError("The existing job identifiers are invalid.")
        keys.add(key)
    return policy


def publish_new(path, content, mode):
    """Publish with a no-replace operation on the same filesystem."""
    fd, temporary = tempfile.mkstemp(prefix=".nexora-backup-", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as data:
            os.fchmod(data.fileno(), mode)
            data.write(content)
            data.flush()
            os.fsync(data.fileno())
        os.link(temporary, path)
        directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        os.unlink(temporary)


def timer_text(job_id, calendar):
    return ("[Unit]\nDescription=Nexora scheduled backup\n\n[Timer]\n"
            f"OnCalendar={calendar}\nPersistent=true\nUnit=nexora-backup-job@{job_id}.service\n"
            "\n[Install]\nWantedBy=timers.target\n").encode()


def timers(policy, *, repair=False):
    enabled = []
    for job in policy["jobs"]:
        if not is_root_job(job) or job.get("calendar") is None:
            continue
        moment = calendar_value(job["calendar"])
        unit = f"nexora-backup-job-{job['id']}.timer"
        path = UNITS / unit
        content = timer_text(job["id"], moment)
        try:
            publish_new(path, content, 0o644)
        except FileExistsError:
            if repair:
                # Preserve explicit systemd overrides and enablement decisions.
                info = path.lstat()
                if not (info.st_uid == 0 and stat.S_ISLNK(info.st_mode)):
                    protected_file(path)
                continue
            protected_file(path)
            if path.read_bytes() != content:
                raise PolicyError(f"Timer {unit} has a different configuration. It was preserved.")
        enabled.append(unit)
    if enabled:
        checked_call("/usr/bin/systemctl", "daemon-reload")
        checked_call("/usr/bin/systemctl", "enable", "--now", *enabled)


@contextlib.contextmanager
def policy_lock():
    path = POLICY.with_name(".nexora-provision-snapshots.lock")
    fd = os.open(path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
    with os.fdopen(fd, "rb") as handle:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or info.st_nlink != 1 or info.st_mode & 0o077:
            raise PolicyError("The backup policy lock could not be verified.")
        fcntl.flock(handle.fileno(), fcntl.LOCK_EX)
        yield


def old_timer(job):
    name = f"nexora-backup-job-{job['id']}.timer"
    path = UNITS / name
    try:
        info = protected_file(path)
    except FileNotFoundError:
        return None
    moment = job.get("calendar")
    if (info.st_size > 4096 or not isinstance(moment, str) or not CALENDAR.fullmatch(moment)
            or path.read_bytes() != timer_text(job["id"], moment)):
        raise PolicyError(f"{name} differs from Nexora's generated timer.")
    properties = checked_call("/usr/bin/systemctl", "show",
                              "--property=FragmentPath,DropInPaths,ActiveState,UnitFileState", name)
    actual = dict(line.split("=", 1) for line in properties.splitlines() if "=" in line)
    if actual.get("FragmentPath") != str(path) or actual.get("DropInPaths") != "":
        raise PolicyError(f"{name} uses external configuration.")
    if (actual.get("ActiveState") in {"inactive", "failed"}
            and actual.get("UnitFileState") in {"disabled", "masked", "masked-runtime"}):
        return None
    return name


def retire_legacy_timers(existing):
    from engine import locked
    if existing is None:
        return
    candidates = []
    for job in existing["jobs"]:
        if is_root_job(job):
            continue
        try:
            timer = old_timer(job)
        except PolicyError as error:
            print(f"Review this timer manually: {error}", file=sys.stderr)
            continue
        if timer is not None:
            candidates.append((job, timer))
    if not candidates:
        return
    for _, timer in candidates:
        print(f"Retire {timer}")
    if not confirm("Disable these Nexora-managed Server Backup schedules and keep their data and protected policy references?"):
        return
    with policy_lock(), locked("operation.lock") as idle:
        if not idle:
            raise PolicyError("Wait for the active backup before retiring schedules.")
        if read_policy() != existing:
            raise PolicyError("The backup policy changed after approval.")
        verified = []
        for job, timer in candidates:
            current = old_timer(job)
            if current is None:
                continue
            if current != timer:
                raise PolicyError("A selected timer changed after approval.")
            verified.append(timer)
        for timer in verified:
            checked_call("/usr/bin/systemctl", "disable", "--now", timer)


def choose_root_replica(mounts, current):
    from replication import destination_support, snapper_configuration

    if not any(row["mount"] == "/" for row in mounts):
        raise PolicyError("Independent System Backup requires a Btrfs root filesystem.")
    source, destination = validate_destination(choose_mount(mounts, current), mounts, current)
    snapper_configuration("/")
    if not destination_support(destination["identity"]["uuid"]):
        raise PolicyError("The destination is not verified as a supported LUKS-backed Btrfs filesystem.")
    print("System Backup source: / (root subvolume only)")
    print(f"Destination: {destination['mount']}")
    print("Separate mounts, including boot and EFI filesystems, are outside the root snapshot.")
    print("A separate filesystem may use the same physical devices.")
    if not confirm("Authorize replication of root snapshots to this encrypted destination?"):
        return None
    return {"id": "job-" + secrets.token_hex(8), "label": "System root replication", "kind": "btrfs", "source": "/",
            "source_identity": source["identity"], "destination": destination["mount"],
            "destination_identity": destination["identity"], "calendar": schedule()}


def configure(existing):
    from engine import atomic

    current = existing["jobs"] if existing else []
    if any(is_root_job(job) and job["kind"] == "btrfs" for job in current):
        print("Existing independent System Backup destination and schedule preserved.")
        return
    if not confirm("Configure independent replication of System Backup root snapshots?"):
        return
    if len(current) >= MAX_JOBS:
        raise PolicyError("The backup policy has reached its registration limit.")
    job = choose_root_replica(read_mounts(), current)
    if job is None:
        return
    print(f"Schedule: {job['calendar'] or 'Manual only'}")
    if not confirm("Save this System Backup destination and schedule?"):
        return
    POLICY.parent.mkdir(mode=0o755, exist_ok=True)
    marker = POLICY.parent / "backup-initial-pending"
    with policy_lock():
        if read_policy() != existing or marker.exists() or marker.is_symlink():
            raise PolicyError("The backup policy or initial request changed during review.")
        configured = {"version": 1, "jobs": [*current, job]}
        if existing is None:
            publish_new(POLICY, json.dumps(configured, ensure_ascii=False).encode(), 0o600)
        else:
            atomic(POLICY, configured)
        publish_new(marker, (job["id"] + "\n").encode(), 0o600)


def main(args):
    if os.geteuid() != 0 or args not in ([], ["--initial"], ["--repair"], ["--retire-server-backup"]):
        raise PolicyError("Run this setup as root.")
    existing = read_policy()
    if args == ["--retire-server-backup"]:
        from engine import directory, STATE
        directory(STATE)
        retire_legacy_timers(existing)
        return
    if args == ["--repair"]:
        if existing is None:
            raise PolicyError("Repair requires an existing backup policy.")
        timers(existing, repair=True)
        return
    if args == ["--initial"]:
        marker = POLICY.parent / "backup-initial-pending"
        if existing is None or not marker.exists():
            return
        protected_file(marker, private=True)
        identifiers = marker.read_text().splitlines()
        jobs = {job["id"]: job for job in existing["jobs"]}
        if len(identifiers) > MAX_JOBS or len(set(identifiers)) != len(identifiers) or any(name not in jobs for name in identifiers):
            raise PolicyError("The initial backup marker does not match the configured jobs.")
        selected = [jobs[name] for name in identifiers if is_root_job(jobs[name])]
        timers({"jobs": selected})
        if selected:
            checked_call("/usr/bin/systemctl", "start", "--no-block",
                         *(f"nexora-backup-job@{job['id']}.service" for job in selected))
        marker.unlink()
        return
    configure(existing)

if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except (EOFError, OSError, ValueError, KeyError, subprocess.TimeoutExpired, PolicyError,
            RuntimeError) as error:
        print(f"Nexora backup setup: {error}", file=sys.stderr)
        sys.exit(1)
