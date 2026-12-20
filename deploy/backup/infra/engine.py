#!/usr/bin/python3 -I
"""Run registered local backup jobs and publish metadata for the Nexora API."""

import contextlib
import datetime
import fcntl
import importlib
import json
import os
import re
import stat
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path, PurePosixPath

POLICY = Path("/etc/nexora/backup-jobs.json")
STATE = Path("/var/lib/nexora-backup-jobs")
REPORT = Path("/run/nexora-backup-infra")
BOOT_ID = Path("/proc/sys/kernel/random/boot_id")
JOB_ID = re.compile(r"[a-z0-9][a-z0-9-]{0,31}")
ARTIFACT = re.compile(r"[A-Za-z0-9_.:-]{1,96}")
ENV = {"PATH": "/usr/bin", "LC_ALL": "C.UTF-8", "TZ": "UTC"}
KINDS = {"folder", "btrfs", "snapshot"}
BACKGROUND_JOB_PROTOCOL = 1
STAGES = {"checking_destination", "backing_up", "snapshotting", "sending", "receiving", "verifying", "retention"}
ERRORS = {
    "destination_absent", "destination_unavailable", "destination_changed", "destination_full",
    "source_unavailable", "source_changed", "insufficient_space", "repository_unavailable", "repository_changed",
    "verification_failed", "unsupported", "configuration_invalid", "operation_failed", "retention_failed",
}


def now():
    return time.time_ns() // 1_000_000


def trusted_json(path, limit, missing=None, private=True):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    except FileNotFoundError:
        return missing
    with os.fdopen(fd, "rb") as handle:
        info = os.fstat(handle.fileno())
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or info.st_nlink != 1
                or info.st_mode & (0o077 if private else 0o022) or info.st_size > limit):
            raise ValueError("Unsafe backup metadata.")
        body = handle.read(limit + 1)
    if len(body) > limit:
        raise ValueError("Backup metadata exceeds its configured limit.")
    return json.loads(body)


def absolute(value):
    return (isinstance(value, str) and value.startswith("/") and len(value.encode()) <= 1024
            and not any(ord(char) < 32 or 127 <= ord(char) <= 159 for char in value)
            and str(PurePosixPath(value)) == value
            and "//" not in value and all(part != ".." for part in value.split("/")))


def bounded(value, limit):
    return (isinstance(value, str) and 0 < len(value.encode()) <= limit
            and all(char.isprintable() for char in value))


def valid_identity(value):
    return (isinstance(value, dict)
            and all(key in value for key in ("uuid", "fstype", "fsroot"))
            and bounded(value["uuid"], 128) and bounded(value["fstype"], 32) and absolute(value["fsroot"]))


def load_jobs():
    raw = trusted_json(POLICY, 128 * 1024, missing={"version": 1, "jobs": []})
    if not isinstance(raw, dict) or raw.get("version") != 1 or not isinstance(raw.get("jobs"), list):
        raise ValueError("Unsupported backup policy.")
    jobs = {}
    if len(raw["jobs"]) > 24:
        raise ValueError("Too many backup jobs.")
    for job in raw["jobs"]:
        if not isinstance(job, dict):
            raise ValueError("Invalid backup policy.")
        name = job.get("id")
        kind = job.get("kind")
        calendar = job.get("calendar")
        if (not isinstance(name, str) or not JOB_ID.fullmatch(name) or name in jobs
                or not isinstance(kind, str) or kind not in KINDS
                or not bounded(job.get("label"), 96)
                or not absolute(job.get("source")) or not absolute(job.get("destination"))
                or not valid_identity(job.get("source_identity")) or not valid_identity(job.get("destination_identity"))
                or (calendar is not None and not bounded(calendar, 120))):
            raise ValueError("Invalid backup job.")
        if kind == "folder" and job["source"] == "/":
            raise ValueError("Select an individual folder instead of the whole system.")
        if kind == "snapshot" and (job["source"] != job["destination"] or job["source_identity"] != job["destination_identity"]):
            raise ValueError("A local snapshot must use its source filesystem.")
        jobs[name] = job
    return jobs


def atomic(path, body, mode=0o600, group=None):
    descriptor, temporary = tempfile.mkstemp(dir=path.parent, prefix=".nexora-")
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8") as handle:
            os.fchmod(handle.fileno(), mode)
            if group is not None:
                os.fchown(handle.fileno(), 0, group)
            json.dump(body, handle, ensure_ascii=False, separators=(",", ":"))
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, path)
        directory = os.open(path.parent, os.O_DIRECTORY | os.O_RDONLY | os.O_NOFOLLOW)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        Path(temporary).unlink(missing_ok=True)


def directory(path, mode=0o700, group=None):
    path.mkdir(mode=mode, exist_ok=True)
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o022:
        raise ValueError("Unsafe backup state directory.")
    if group is not None:
        os.chown(path, 0, group, follow_symlinks=False)
    os.chmod(path, mode)


@contextlib.contextmanager
def locked(name, *, wait=False):
    with (STATE / name).open("a", encoding="ascii") as handle:
        try:
            fcntl.flock(handle.fileno(), fcntl.LOCK_EX if wait else fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            yield False
        else:
            yield True


def systemd_property(unit, property_name):
    try:
        result = subprocess.run(
            ["/usr/bin/systemctl", "show", unit, f"--property={property_name}", "--value"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL,
            text=True, env=ENV, timeout=2, check=False,
        )
        return result.stdout.strip() if result.returncode == 0 else None
    except (OSError, subprocess.SubprocessError):
        return None


def parse_time(value):
    if not value:
        return None
    try:
        return int(datetime.datetime.strptime(value, "%a %Y-%m-%d %H:%M:%S UTC")
                   .replace(tzinfo=datetime.timezone.utc).timestamp() * 1000)
    except (ValueError, OverflowError):
        return None


def next_time(name):
    return parse_time(systemd_property(f"nexora-backup-job-{name}.timer", "NextElapseUSecRealtime"))


def jobs_for_running():
    from applications import ID, describe
    jobs = load_jobs()
    app, project = describe()
    for job in jobs.values():
        if project is not None and job["kind"] == "folder" and job["source"] == project:
            job["application"] = "Immich configuration"
    if app is not None and ID not in jobs:
        jobs[ID] = app
    return jobs


def history(name):
    return trusted_json(STATE / f"{name}.json", 64 * 1024, missing=[])


def reconciled(entries, name, boot_id):
    recent = entries[0] if entries else None
    if not recent or recent["status"] != "running":
        return entries
    kind = "verify" if recent["action"] == "verify" else "manual" if recent.get("manual") else "job"
    owner = recent.get("operation_id")
    unit = (f"nexora-backup-background@{owner}.service" if owner
            else f"nexora-backup-{kind}@{name}.service")
    if recent["boot_id"] != boot_id or (
        now() - recent["started_at_ms"] > 15_000
        and systemd_property(unit, "ActiveState") in {"failed", "inactive"}
    ):
        return [{**recent, "status": "interrupted", "error_code": "operation_failed"}, *entries[1:]]
    return entries


def report_rows(jobs, boot_id):
    for name, policy in jobs.items():
        entries = reconciled(history(name), name, boot_id)
        recent = entries[0] if entries else None
        last = next((entry.get("finished_at_ms") for entry in entries
                     if entry.get("status") == "succeeded" and entry.get("action") == "run"), None)
        row = {
            "id": name, "label": policy["label"], "kind": policy["kind"], "source": policy["source"],
            "destination": policy["destination"], "calendar": policy.get("calendar"),
            "next_at_ms": (parse_time(policy.get("external_next")) if policy["kind"] == "application"
                           else next_time(name) if policy.get("calendar") else None),
            "last_success_ms": max(last or 0, policy.get("external_last_success") or 0) or None,
            "latest": recent, "history": entries[:8],
        }
        if "application" in policy:
            row["application"] = policy["application"]
        if policy["kind"] == "snapshot":
            row["retention"] = policy.get("retention", {})
        yield row


def publish(jobs):
    import grp
    try:
        group = grp.getgrnam("nexora").gr_gid
    except KeyError:
        return
    directory(REPORT, mode=0o750, group=group)
    with locked("report.lock") as writer:
        if not writer:
            return
        boot_id = BOOT_ID.read_text(encoding="ascii").strip()
        body = {"version": 1, "status": "configured" if jobs else "not_configured",
                "generated_at_ms": now(), "jobs": list(report_rows(jobs, boot_id))}
        atomic(REPORT / "status.json", body, mode=0o640, group=group)


def publish_if_available(jobs):
    try:
        publish(jobs)
    except (OSError, ValueError):
        print("System Backup metadata could not be published.", file=sys.stderr)


def runner(kind, action):
    name, call = {
        ("folder", "run"): ("folders", "run_folder"),
        ("folder", "verify"): ("folders", "verify_folder"),
        ("btrfs", "run"): ("replication", "run_replication"),
        ("btrfs", "verify"): ("replication", "verify_replication"),
        ("snapshot", "run"): ("local_snapshot", "run_snapshot"),
        ("application", "run"): ("applications", "run_database"),
    }[kind, action]
    return getattr(importlib.import_module(name), call)


def run_job(jobs, name, action, *, manual=False, observer=None, result_record=None, owner=None):
    policy = jobs[name]
    with locked("operation.lock", wait=True) as admitted:
        if not admitted:
            print("A backup operation is already active.", file=sys.stderr)
            return 75
        previous = history(name)
        record = {"id": uuid.uuid4().hex, "action": action, "manual": manual,
                  "status": "running", "stage": "checking_destination",
                  "boot_id": BOOT_ID.read_text(encoding="ascii").strip(), "started_at_ms": now()}
        if owner is not None:
            record["operation_id"] = owner
        # The operation lock is held, so an unfinished older record has no live worker.
        previous = [{**entry, "status": "interrupted", "error_code": "operation_failed"}
                    if entry.get("status") == "running" else entry for entry in previous]
        last_success = next((entry for entry in previous
                             if entry.get("status") == "succeeded" and entry.get("action") == "run"), None)
        previous = previous[:14]
        if last_success is not None and last_success not in previous:
            previous.append(last_success)

        def persist():
            atomic(STATE / f"{name}.json", [record, *previous])

        def progress(stage, transferred=None):
            if stage in STAGES:
                record["stage"] = stage
                if observer is not None:
                    observer(stage)
            if type(transferred) is int and 0 <= transferred <= (1 << 63) - 1:
                record["bytes"] = transferred
            current = time.monotonic()
            if current - progress.last >= 3:
                persist()
                if current - progress.last_report >= 4:
                    publish_if_available(jobs)
                    progress.last_report = current
                progress.last = current

        progress.last = time.monotonic()
        progress.last_report = progress.last
        persist()
        publish_if_available(jobs)
        code = 0
        try:
            result = runner(policy["kind"], action)(policy, progress)
            if not isinstance(result, dict) or result.get("verified") is not True:
                raise ValueError("Backup artifact did not verify.")
            artifact, size = result.get("artifact"), result.get("bytes")
            if isinstance(artifact, str) and ARTIFACT.fullmatch(artifact):
                record["artifact"] = artifact
            if type(size) is int and 0 <= size <= (1 << 63) - 1:
                record["bytes"] = size
            record.update(status="succeeded", verified=True, retention_warning=bool(result.get("warning")))
        except Exception as failure:
            error = getattr(failure, "error_code", None)
            record.update(status="failed", error_code=error if isinstance(error, str) and error in ERRORS else "operation_failed")
            code = 1
        finally:
            record["finished_at_ms"] = now()
            persist()
            if result_record is not None:
                result_record.update(record)
            publish_if_available(jobs)
        return code


def main(args):
    if os.geteuid() != 0:
        return 1
    os.umask(0o077)
    os.environ.clear()
    os.environ.update(ENV)
    # Python isolated mode omits the entry point directory from its import path.
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import manual
    try:
        directory(STATE)
        if len(args) in {3, 4} and args[0] == "registered-schedule" and JOB_ID.fullmatch(args[1]):
            retention = manual.retention_settings(json.loads(args[3])) if len(args) == 4 else None
            manual.set_schedule(sys.modules[__name__], args[1], args[2] or None, retention)
            return 0
        jobs = jobs_for_running()
        if len(args) >= 3 and args[0] == "launch" and all(JOB_ID.fullmatch(name) for name in args[2:]):
            action, identifiers = args[1], args[2:]
            active = manual.policy.checked_call("/usr/bin/systemctl", "list-units", "--all", "--plain",
                "--no-legend", "--no-pager", "--state=activating,active,deactivating", "nexora-backup-*@*.service")
            queued = manual.policy.checked_call("/usr/bin/systemctl", "list-jobs", "--no-legend", "--no-pager")
            manual.launch(jobs, identifiers, action, set((active + "\n" + queued).split()))
            return 0
        if args == ["report"]:
            publish(jobs)
            return 0
        if len(args) == 2 and args[0] == "validate":
            return 0 if args[1] in jobs else 1
        if len(args) == 2 and args[0] in {"run", "manual", "verify"} and args[1] in jobs and (
            args[0] != "verify" or jobs[args[1]]["kind"] not in {"snapshot", "application"}
        ):
            return run_job(jobs, args[1], "run" if args[0] == "manual" else args[0], manual=args[0] == "manual")
    except (OSError, KeyError, manual.policy.PolicyError):
        print("The backup policy or local job state could not be verified.", file=sys.stderr)
    except ValueError as failure:
        message = str(failure)
        print(message if len(message) <= 150 and message.isprintable() else "The backup request could not be verified.",
              file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
