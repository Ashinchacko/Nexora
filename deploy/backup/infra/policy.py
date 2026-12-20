#!/usr/bin/python -I
"""Interactive provisioning for explicitly authorized backup jobs."""

import csv
import getpass
import io
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import stat
import subprocess
import sys
import tempfile
import warnings


POLICY = Path("/etc/nexora/backup-jobs.json")
SECRETS = POLICY.parent / "backup-secrets"
UNITS = Path("/etc/systemd/system")
MAX_JOBS = 24
IDENTIFIER = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?")
REPO_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
REPO_ID = re.compile(r"[a-f0-9]{64}")
CALENDAR = re.compile(r"[A-Za-z0-9:*.,/~ -]{1,100}", re.ASCII)
TEMPLATES = {
    "1": ("Recommended", {"daily": 7, "weekly": 4, "monthly": 2}),
    "2": ("Minimal", {"daily": 3, "weekly": 2, "monthly": 0}),
    "3": ("Advanced", {"daily": 14, "weekly": 8, "monthly": 6}),
    "4": ("Custom", None),
    "5": ("Manual only", {"daily": 7, "weekly": 4, "monthly": 2}),
}
TARGET_FILESYSTEMS = {"btrfs", "ext4", "xfs", "f2fs"}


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


def beneath(path, base):
    return path == base or path.startswith(base.rstrip("/") + "/")


def source_mount(source, mounts):
    owners = [row for row in mounts if beneath(source, row["mount"])]
    if not owners:
        raise PolicyError("The selected folder is outside the supported mount inventory.")
    return max(owners, key=lambda row: len(row["mount"]))


def validate_paths(kind, source, destination, mounts, current):
    path_text(source)
    path_text(destination)
    if not os.path.isdir(source):
        raise PolicyError("The source directory does not exist.")
    src = source_mount(source, mounts)
    dst = next((row for row in mounts if row["mount"] == destination), None)
    if kind == "snapshot":
        if (source != destination or source != src["mount"]
                or src["identity"]["fstype"] != "btrfs" or src["read_only"]):
            raise PolicyError("Select an exact writable Btrfs mount with an existing Snapper configuration.")
        if any(job["kind"] == "snapshot" and job["source"] == source for job in current):
            raise PolicyError("A local snapshot job already protects this mount.")
        return src, src
    if dst is None or dst["read_only"] or dst["mount"] == "/":
        raise PolicyError("Select an existing writable mount other than the system root.")
    if src["identity"]["uuid"] == dst["identity"]["uuid"]:
        raise PolicyError("The selected destination shares the source filesystem UUID.")
    if beneath(source, destination):
        raise PolicyError("A backup source cannot be inside its destination.")
    if kind == "folder":
        protected = ("/etc/nexora", "/var/lib/nexora", "/var/lib/nexora-data", "/var/lib/containers",
                      "/etc/ssh", "/root/.ssh", "/run/nexora-backup", "/run/nexora-backup-ops")
        if source == "/" or any(beneath(source, path) or beneath(path, source) for path in protected):
            raise PolicyError("Choose a specific data folder outside protected paths.")
        if any(part in {".ssh", ".gnupg", ".snapshots", "NexoraBackups"} for part in Path(source).parts):
            raise PolicyError("This source contains a protected path component.")
    elif kind == "btrfs":
        if source != src["mount"] or any(row["identity"]["fstype"] != "btrfs" for row in (src, dst)):
            raise PolicyError("Replication requires a Btrfs source mounted at its exact path and a distinct Btrfs destination.")
        if dst["identity"]["fsroot"] != "/":
            raise PolicyError("Replication requires the top-level destination Btrfs mount.")
    for job in current:
        if job["kind"] == "snapshot":
            continue
        if (beneath(source, job["source"]) or beneath(job["source"], source)) and (
            src["identity"] == job["source_identity"]
        ):
            raise PolicyError("Another job already protects an overlapping source on this filesystem.")
        if beneath(source, job["destination"]) or beneath(job["source"], destination):
            raise PolicyError("The source and destination must stay outside other backup repositories.")
    return src, dst


def confirm_snapshot_configuration(source, run=checked_call):
    listing = run("/usr/bin/snapper", "--csvout", "list-configs", "--columns", "config,subvolume")
    matches = [row.get("config", "") for row in csv.DictReader(io.StringIO(listing))
               if row.get("subvolume") == source]
    if len(matches) != 1 or not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_-]{0,63}", matches[0]):
        raise PolicyError("The mount needs a unique existing Snapper configuration.")
    settings = run("/usr/bin/snapper", "--config", matches[0], "--csvout", "get-config", "--columns", "key,value")
    values = {row["key"]: row["value"] for row in csv.DictReader(io.StringIO(settings))}
    if values.get("SUBVOLUME") != source or values.get("FSTYPE") != "btrfs" or values.get("TIMELINE_CREATE") != "no":
        raise PolicyError("Verify the Snapper Btrfs target and disable its shared timeline before scheduling managed local snapshots.")


def confirm(message):
    return input(f"{message} [y/N] ").strip().lower() in {"y", "yes"}


def choose_mount(rows):
    choices = [row for row in rows if row["mount"] != "/" and not row["read_only"]]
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


def schedule(template, kind):
    if template == "5":
        return None
    print("1. Every 30 min  2. Hourly  3. Every 6h  4. Every 12h  5. Daily")
    print("6. Weekly  7. Monthly  8. Custom systemd calendar  9. Manual only")
    default = "3" if kind in {"btrfs", "snapshot"} and template == "3" else "5"
    selection = input(f"Independent backup schedule [{default}]: ").strip() or default
    if selection == "9":
        return None
    definitions = {"1": "*-*-* *:00,30:00", "2": "hourly", "3": "*-*-* 00,06,12,18:00:00",
                   "4": "*-*-* 00,12:00:00", "6": "weekly", "7": "monthly"}
    if selection == "5":
        default_time = "02:00" if kind in {"btrfs", "snapshot"} else "04:00"
        moment = input(f"Local time [{default_time}]: ").strip() or default_time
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


def password_file(name, initialize):
    folder = SECRETS.lstat()
    if not stat.S_ISDIR(folder.st_mode) or folder.st_uid != 0 or folder.st_mode & 0o077:
        raise PolicyError("The password directory is not private to root.")
    path = SECRETS / name
    try:
        info = protected_file(path, private=True)
    except FileNotFoundError:
        if not initialize:
            raise
        print("Store the repository password somewhere outside the source and destination before continuing.")
        with warnings.catch_warnings(), open("/dev/tty", "w") as terminal:
            warnings.simplefilter("error", getpass.GetPassWarning)
            first = getpass.getpass("New Restic password: ", stream=terminal)
            second = getpass.getpass("Confirm Restic password: ", stream=terminal)
        if first != second or not 16 <= len(first.encode()) <= 1024 or "\n" in first or "\r" in first:
            raise PolicyError("Enter matching passwords of at least 16 bytes.")
        publish_new(path, (first + "\n").encode(), 0o600)
        info = protected_file(path, private=True)
    if not 0 < info.st_size <= 1025:
        raise PolicyError("The backup password file is empty or too large.")
    return path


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
        if job.get("calendar") is None:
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


def show_inventory(rows):
    print("\nMounted storage")
    for row in rows:
        identity, path = row["identity"], row["mount"]
        try:
            usage = shutil.disk_usage(path)
            capacity = f"{usage.free // 2**20} MiB free of {usage.total // 2**20} MiB"
        except OSError:
            capacity = "capacity unavailable"
        label = row["label"] or row["source"] or path
        label = "".join(char for char in label if char.isprintable())
        print(f"- {label} · {path} · {identity['fstype']} · {identity['uuid']} · {identity['fsroot']} · "
              f"{capacity} · {'read-only' if row['read_only'] else 'read/write'}")


def choose_job(template, mounts, current):
    choices = {"1": "btrfs", "2": "folder", "3": "snapshot"}
    choice = input("Source type [1 Btrfs replication, 2 Selected folder, 3 Managed local snapshot, Enter finish]: ").strip()
    if not choice:
        return None
    if choice not in choices:
        raise PolicyError("Invalid source type.")
    kind = choices[choice]
    source = input("Exact source path: ").strip()
    destination = source if kind == "snapshot" else choose_mount(mounts)
    src, dst = validate_paths(kind, source, destination, mounts, current)
    if kind == "snapshot":
        confirm_snapshot_configuration(source)
    if kind == "btrfs" and not confirm("Replicate this entire subvolume, including ordinary files stored directly inside it?"):
        return None
    if kind != "snapshot":
        print("A separate filesystem may still use the same physical devices.")
    if kind == "btrfs" and not confirm("Confirm that the destination is encrypted and suitable for sensitive snapshot data."):
        return None
    if kind == "btrfs":
        from replication import destination_support

        if not destination_support(dst["identity"]["uuid"]):
            raise PolicyError("The destination is not verified as a supported LUKS-backed Btrfs filesystem.")
    label = input("Short display name: ").strip()
    if not label or len(label.encode()) > 80 or any(not ch.isprintable() for ch in label):
        raise PolicyError("Enter a valid display name.")
    counts = TEMPLATES[template][1]
    if counts is None:
        counts = {}
        for field in ("daily", "weekly", "monthly"):
            value = input(f"Retain {field} backups [0–200]: ").strip()
            if not re.fullmatch(r"[0-9]{1,3}", value) or int(value) > 200:
                raise PolicyError("Invalid retention count.")
            counts[field] = int(value)
        if not any(counts.values()):
            raise PolicyError("Retain at least one backup.")
    job = {"id": "job-" + secrets.token_hex(8), "label": label, "kind": kind, "source": source,
           "source_identity": src["identity"], "destination": destination, "destination_identity": dst["identity"],
           "calendar": schedule(template, kind), "retention": counts}
    if kind == "folder":
        initialize = confirm("Initialize a new encrypted Restic repository? Choose No to use an existing repository.")
        name = input("Restic repository directory name directly below the destination mount: ").strip()
        secret = input("Root-only password filename inside /etc/nexora/backup-secrets: ").strip()
        if not REPO_NAME.fullmatch(name) or not REPO_NAME.fullmatch(secret):
            raise PolicyError("Repository or password filename is invalid.")
        if initialize and not confirm("Create the encrypted repository on the selected destination?"):
            return None
        password = password_file(secret, initialize)
        excludes = []
        while len(excludes) < 32:
            pattern = input("Restic exclusion pattern, such as .cache (Enter to finish): ").strip()
            if not pattern:
                break
            if len(os.fsencode(pattern)) > 240 or any(not ch.isprintable() for ch in pattern):
                raise PolicyError("Invalid exclusion pattern.")
            excludes.append(pattern)
        job.update(repository=name, password_file=str(password), excludes=excludes)
        from folders import initialize_folder_repository, inspect_folder_repository

        identifier = (initialize_folder_repository(job) if initialize
                      else inspect_folder_repository(job, require_id=False))
        if not isinstance(identifier, str) or not REPO_ID.fullmatch(identifier):
            raise PolicyError("The Restic repository identity could not be verified.")
        job["repository_id"] = identifier
    print(f"Scope: {source} → {destination}\nSchedule: {job['calendar'] or 'Manual only'}\nRetention: {counts}")
    return job if confirm("Authorize this scope?") else None


def plan(existing):
    if existing is not None:
        print("Existing backup policy preserved. Rechecking the configured timers.")
        return existing
    mounts = read_mounts()
    show_inventory(mounts)
    print("\nBackup infrastructure configuration")
    for key, (title, _) in TEMPLATES.items():
        print(f"{key}. {title}")
    print("6. Skip")
    selection = input("Choose a backup template [6]: ").strip() or "6"
    if selection == "6":
        return None
    if selection not in TEMPLATES:
        raise PolicyError("Invalid backup template.")
    print("Existing Snapper snapshot schedules and retention stay under System Backup.")
    jobs = []
    while len(jobs) < MAX_JOBS:
        next_job = choose_job(selection, mounts, jobs)
        if next_job is None:
            break
        jobs.append(next_job)
        if not confirm("Configure another independent backup source?"):
            break
    if not jobs or not confirm(f"Save the {TEMPLATES[selection][0]} policy with {len(jobs)} explicitly selected source(s)?"):
        return None
    return {"version": 1, "jobs": jobs}


def main(args):
    if os.geteuid() != 0 or args not in ([], ["--initial"], ["--repair"]):
        raise PolicyError("Run this setup as root.")
    existing = read_policy()
    if args == ["--repair"]:
        if existing is None:
            raise PolicyError("Repair requires an existing backup policy.")
        timers(existing, repair=True)
        return
    if args == ["--initial"]:
        marker = POLICY.parent / "backup-initial-pending"
        if existing is None:
            return
        timers(existing)
        if not marker.exists():
            return
        protected_file(marker, private=True)
        identifiers = marker.read_text().splitlines()
        if identifiers != [job["id"] for job in existing["jobs"]]:
            raise PolicyError("The initial backup marker does not match the configured jobs.")
        if identifiers:
            checked_call("/usr/bin/systemctl", "start", "--no-block",
                         *(f"nexora-backup-job@{key}.service" for key in identifiers))
        marker.unlink()
        return
    configured = plan(existing)
    if configured is None:
        return
    if existing is None:
        POLICY.parent.mkdir(mode=0o755, exist_ok=True)
        publish_new(POLICY, json.dumps(configured, ensure_ascii=False).encode(), 0o600)
        publish_new(POLICY.parent / "backup-initial-pending",
                    ("\n".join(job["id"] for job in configured["jobs"]) + "\n").encode(), 0o600)


if __name__ == "__main__":
    try:
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        main(sys.argv[1:])
    except (EOFError, OSError, ValueError, KeyError, subprocess.TimeoutExpired, PolicyError,
            RuntimeError, getpass.GetPassWarning) as error:
        print(f"Nexora backup setup: {error}", file=sys.stderr)
        sys.exit(1)
