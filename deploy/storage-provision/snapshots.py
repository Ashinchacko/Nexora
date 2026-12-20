"""Register local Snapper protection for freshly provisioned Btrfs storage."""

import contextlib
import csv
import fcntl
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import tempfile


BACKUP_LIB = Path("/usr/local/libexec/nexora-backup-infra")
SNAPPER = "/usr/bin/snapper"
SYSTEMCTL = "/usr/bin/systemctl"
PROFILE_PRESETS = {"recommended": "1", "minimal": "2", "advanced": "3", "manual": "5"}
SCHEDULE_PRESETS = {
    "recommended": "*-*-* 02:00:00",
    "minimal": "weekly",
    "advanced": "*-*-* 00,06,12,18:00:00",
}


class SnapshotSetupError(RuntimeError):
    """An unavailable or incomplete snapshot configuration."""


def trusted(path, *, regular=False, private=False):
    info = path.lstat()
    kind = stat.S_ISREG if regular else stat.S_ISDIR
    if not kind(info.st_mode) or info.st_uid != 0 or info.st_mode & (0o077 if private else 0o022):
        raise SnapshotSetupError(f"Unsafe snapshot configuration path: {path}")
    return info


def trusted_directory(path):
    for directory in (*reversed(path.parents), path):
        trusted(directory)


def backup_policy():
    trusted_directory(BACKUP_LIB)
    for name in ("policy.py", "engine.py", "local_snapshot.py", "replication.py"):
        trusted(BACKUP_LIB / name, regular=True)
    spec = importlib.util.spec_from_file_location("nexora_installed_backup_policy", BACKUP_LIB / "policy.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    trusted_directory(module.POLICY.parent)
    trusted_directory(module.UNITS)
    trusted(Path(SNAPPER), regular=True)
    for name in ("nexora-backup-job@.service", "nexora-backup-infra-report.timer"):
        trusted(module.UNITS / name, regular=True)
    return module


def validated_job(plan, policy):
    identifier = plan["id"]
    target = plan["target"]
    if (not re.fullmatch(r"[a-f0-9]{32}", identifier)
            or not re.fullmatch(r"/Storage/[A-Za-z0-9][A-Za-z0-9._-]{0,63}", target)):
        raise SnapshotSetupError("Invalid snapshot job identity or mount path.")
    label = plan["name"]
    if not label or len(label.encode()) > 80 or not label.isprintable():
        raise SnapshotSetupError("Invalid snapshot job label.")
    kind = plan["snapshot"]
    calendar = None
    if kind == "custom":
        field_names = ("daily", "weekly", "monthly")
        retention = {key: plan.get(key) for key in field_names}
        if (any(type(count) is not int or not 0 <= count <= 200 for count in retention.values())
                or not any(retention.values())):
            raise SnapshotSetupError("Set custom retention counts between 0 and 200. At least one must be positive.")
        calendar = plan.get("calendar")
        if not isinstance(calendar, str):
            raise SnapshotSetupError("A custom snapshot schedule is required.")
    elif kind in PROFILE_PRESETS:
        retention = dict(policy.TEMPLATES[PROFILE_PRESETS[kind]][1])
        calendar = SCHEDULE_PRESETS.get(kind)
    else:
        raise SnapshotSetupError("Unsupported snapshot policy.")
    if calendar is not None:
        calendar = policy.calendar_value(calendar)
    return {
        "id": f"p-{identifier[:30]}", "label": label, "kind": "snapshot",
        "source": target, "destination": target, "calendar": calendar,
        "retention": retention,
    }


def read_current(policy):
    try:
        start = trusted(policy.POLICY, regular=True, private=True)
    except FileNotFoundError:
        return {"version": 1, "jobs": []}, None
    value = policy.read_policy()
    end = trusted(policy.POLICY, regular=True, private=True)
    if value is None or (start.st_dev, start.st_ino, start.st_ctime_ns) != (end.st_dev, end.st_ino, end.st_ctime_ns):
        raise SnapshotSetupError("Backup policy changed during review.")
    return value, end


def verify_availability(policy, job, current):
    jobs = current["jobs"]
    if len(jobs) >= policy.MAX_JOBS:
        raise SnapshotSetupError("No empty slot remains for snapshot protection.")
    if any(job["id"] == row["id"] or
           job["source"] in (row.get("source"), row.get("destination")) for row in jobs):
        raise SnapshotSetupError("An existing backup job already uses this identifier or mount path.")
    configs = policy.checked_call(SNAPPER, "--utc", "--csvout", "list-configs",
                                  "--columns", "config,subvolume")
    if any(row["config"] == job["id"] or row["subvolume"] == job["source"]
           for row in csv.DictReader(io.StringIO(configs), strict=True)):
        raise SnapshotSetupError("An existing Snapper configuration uses this identifier or mount path.")
    timer = policy.UNITS / f"nexora-backup-job-{job['id']}.timer"
    if os.path.lexists(timer):
        raise SnapshotSetupError("A timer already uses this snapshot identifier.")


@contextlib.contextmanager
def snapshot_errors():
    try:
        yield
    except SnapshotSetupError:
        raise
    except (OSError, ValueError, TypeError, KeyError, csv.Error, subprocess.SubprocessError) as error:
        raise SnapshotSetupError("Snapshot setup could not verify a required dependency or operation.") from error


def preflight_snapshots(plan):
    if plan["snapshot"] == "skip":
        return
    with snapshot_errors():
        policy = backup_policy()
        with policy_errors(policy):
            job = validated_job(plan, policy)
            current, _ = read_current(policy)
            verify_availability(policy, job, current)


@contextlib.contextmanager
def policy_errors(policy):
    try:
        yield
    except policy.PolicyError as error:
        raise SnapshotSetupError(str(error)) from error


@contextlib.contextmanager
def policy_lock(policy):
    path = policy.POLICY.with_name(".nexora-provision-snapshots.lock")
    flags = os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK
    with os.fdopen(os.open(path, flags, 0o600), "r+") as lock:
        info = os.fstat(lock.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o077:
            raise SnapshotSetupError("Unsafe snapshot policy lock.")
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        yield


def mounted_identity(policy, job, fsid, subvolume):
    target = job["source"]
    mountpoint = Path(target)
    trusted_directory(mountpoint)
    mountinfo = policy.checked_call(
        "/usr/bin/findmnt", "--json", "--mountpoint", target,
        "--output", "TARGET,FSTYPE,UUID,FSROOT,OPTIONS,ID",
    )
    rows = json.loads(mountinfo)["filesystems"]
    expected = {"fstype": "btrfs", "uuid": fsid, "fsroot": "/" + subvolume}
    if (len(rows) != 1 or rows[0].get("target") != target or not rows[0].get("id")
            or "rw" not in (rows[0].get("options") or "").split(",")
            or any(rows[0].get(key) != value for key, value in expected.items())):
        raise SnapshotSetupError("The mounted snapshot target changed.")
    return expected, rows[0]["id"]


def append_job(policy, current, saved, job):
    updated = {**current, "jobs": [*current["jobs"], job]}
    content = json.dumps(updated, ensure_ascii=False).encode()
    if len(content) > 128 * 1024:
        raise SnapshotSetupError("No space remains in the backup policy.")
    if saved is None:
        policy.publish_new(policy.POLICY, content, 0o600)
        return
    descriptor, temporary = tempfile.mkstemp(dir=policy.POLICY.parent, prefix=".nexora-provision-backup-")
    try:
        with os.fdopen(descriptor, "wb") as output:
            os.fchmod(output.fileno(), 0o600)
            output.write(content)
            output.flush()
            os.fsync(output.fileno())
        latest, recent = read_current(policy)
        if (not recent or latest != current
                or (saved.st_dev, saved.st_ino, saved.st_ctime_ns) != (recent.st_dev, recent.st_ino, recent.st_ctime_ns)):
            raise SnapshotSetupError("Backup policy changed before registration. Existing jobs were preserved.")
        os.replace(temporary, policy.POLICY)
        directory = os.open(policy.POLICY.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        Path(temporary).unlink(missing_ok=True)


def configure_snapshots(plan, fsid):
    if plan["snapshot"] == "skip":
        return None
    with snapshot_errors():
        policy = backup_policy()
        with policy_errors(policy), policy_lock(policy):
            job = validated_job(plan, policy)
            current, saved = read_current(policy)
            verify_availability(policy, job, current)
            identity, mount_id = mounted_identity(policy, job, fsid, plan["subvolume"])
            if os.path.lexists(Path(job["source"]) / ".snapshots"):
                raise SnapshotSetupError("The snapshot directory already exists.")
            command = (SNAPPER, "--config", job["id"])
            policy.checked_call(*command, "create-config", job["source"])
            policy.checked_call(*command, "set-config", "TIMELINE_CREATE=no", "TIMELINE_CLEANUP=no",
                                "NUMBER_CLEANUP=no", "EMPTY_PRE_POST_CLEANUP=no")
            if mounted_identity(policy, job, fsid, plan["subvolume"]) != (identity, mount_id):
                raise SnapshotSetupError("The mount changed during snapshot setup.")
            job.update(source_identity=identity, destination_identity=identity)
            append_job(policy, current, saved, job)
        # The existing worker creates and verifies the first restore point and
        # publishes its history. A failed run leaves configuration for review.
        unit = f"nexora-backup-job@{job['id']}.service"
        initial = subprocess.run(
            [SYSTEMCTL, "start", unit], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL, timeout=300, check=False,
            env={"PATH": "/usr/bin", "LC_ALL": "C"},
        )
        if initial.returncode:
            raise SnapshotSetupError("The initial snapshot could not be verified. The backup job is registered for review.")
        with policy_errors(policy):
            policy.timers({"jobs": [job]})
        return job["id"]
