"""Persistent, root-owned manual backup requests, entered through the SSH helper."""

import base64
import contextlib
import csv
import grp
import hashlib
import io
import json
import os
from pathlib import Path
import pwd
import re
import signal
import stat
import subprocess
import sys
import tempfile
import time

STATE = Path("/var/lib/nexora-backup-background")
PROGRESS = Path("/var/lib/nexora-backup-progress")
INFRA = Path("/usr/local/libexec/nexora-backup-infra")
ACTIVE = {"queued", "running"}
OPERATIONS = {"create", "run_backup", "run_sources"}
ID = re.compile(r"[0-9a-f]{32}")
ROOT = 0


class Rejected(Exception):
    pass


def unit(identifier):
    return f"nexora-backup-background@{identifier}.service"


def answer(job=None, error=None):
    print(json.dumps({"protocol": 1, "job": job, "error": error}, ensure_ascii=True), flush=True)


def account(login=None, uid=None):
    user = pwd.getpwnam(login) if login else pwd.getpwuid(uid)
    group = grp.getgrnam("nexora-backup").gr_gid
    if uid != user.pw_uid or uid < 1000 or uid == 65534 or group not in os.getgrouplist(user.pw_name, user.pw_gid):
        raise Rejected("Enroll this Linux account for Backup and reconnect SSH.")
    return user, group


def directory(path, group=None):
    info = path.lstat()
    if (info.st_uid != ROOT or not stat.S_ISDIR(info.st_mode) or info.st_mode & 0o027 or
            (group is not None and info.st_gid != group)):
        raise Rejected("The background backup state directory is unsafe. Run Backup repair.")


def read(path):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return None
    with os.fdopen(fd, "rb") as handle:
        info = os.fstat(fd)
        if (info.st_uid != ROOT or not stat.S_ISREG(info.st_mode) or info.st_mode & 0o027 or
                info.st_size > 64 * 1024):
            raise Rejected("The background backup record could not be verified.")
        data = handle.read(64 * 1024 + 1)
    if len(data) > 64 * 1024:
        raise Rejected("The background backup record is too large.")
    return json.loads(data)


def write(path, value, group=None, exclusive=False):
    fd, temp = tempfile.mkstemp(dir=path.parent, prefix=".backup-")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            if group is not None:
                os.fchown(handle.fileno(), ROOT, group)
                os.fchmod(handle.fileno(), 0o640)
            json.dump(value, handle, ensure_ascii=True, separators=(",", ":"))
            handle.flush()
            os.fsync(handle.fileno())
        if exclusive:
            os.link(temp, path)
        else:
            os.replace(temp, path)
        directory_fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(directory_fd)
        finally:
            os.close(directory_fd)
    finally:
        Path(temp).unlink(missing_ok=True)


def visible(record):
    value = {key: record[key] for key in ("id", "operation", "status", "stage", "created_at_ms",
            "started_at_ms", "finished_at_ms", "snapshot_id", "error", "results") if key in record}
    if "error" in value:
        value["error"] = safe_error(value["error"])
    return value


def safe_error(text):
    return "".join(char if char.isprintable() else " " for char in str(text))[:320]


def persist(record, group, *, latest=False):
    identifier, uid = record["id"], record["uid"]
    write(STATE / f"{identifier}.json", record)
    public = {**visible(record), "boot_id": record["boot_id"]}
    write(PROGRESS / f"{uid}-{identifier}.json", public, group)
    if latest:
        write(PROGRESS / f"{uid}-latest.json", {"id": identifier}, group)


def observed(record, helper):
    if record is None or record["status"] not in ACTIVE:
        return record
    rebooted = helper.BOOT.read_text().strip() != record["boot_id"]
    old = helper.now() - record["created_at_ms"] > 20_000
    if rebooted or (old and helper.run(["/usr/bin/systemctl", "is-active", unit(record["id"])]).stdout.strip()
                    in {"inactive", "failed", "unknown"}):
        return {**record, "status": "interrupted", "finished_at_ms": helper.now(),
                "error": "The server backup worker was interrupted. Review the recorded result before retrying."}
    return record


def infra():
    if not INFRA.is_dir():
        raise Rejected("Backup Infrastructure is missing. Run Backup repair for registered jobs.")
    for path in (INFRA, INFRA / "engine.py", INFRA / "manual.py"):
        info = path.lstat()
        if info.st_uid != ROOT or info.st_mode & 0o022 or stat.S_ISLNK(info.st_mode):
            raise Rejected("Backup Infrastructure assets could not be verified. Run Backup repair.")
    sys.path.insert(0, str(INFRA))
    import engine
    import manual
    if getattr(engine, "BACKGROUND_JOB_PROTOCOL", None) != 1:
        raise Rejected("The registered backup worker is outdated. Repair Backup Infrastructure on the server.")
    return engine, manual


def job_bindings(request, *, reject_busy=False):
    engine, manual = infra()
    jobs = engine.jobs_for_running()
    batch = request["op"] == "run_sources"
    identifiers = request["jobs"] if batch else [request["job"]]
    try:
        manual.units_for(jobs, identifiers, "server" if batch else "run")
    except ValueError as exc:
        raise Rejected(str(exc)) from exc
    if reject_busy:
        try:
            active = manual.policy.checked_call("/usr/bin/systemctl", "list-units", "--all",
                "--plain", "--no-legend", "--no-pager", "--state=activating,active,deactivating",
                "nexora-backup-*@*.service")
            queued = manual.policy.checked_call("/usr/bin/systemctl", "list-jobs", "--no-legend", "--no-pager")
        except manual.policy.PolicyError as exc:
            raise Rejected("The server could not check for existing backup jobs.") from exc
        running = set((active + "\n" + queued).split())
        if any(f"nexora-backup-{kind}@{name}.service" in running
               for name in identifiers for kind in ("job", "manual", "verify")):
            raise Rejected("A selected backup source already has an active or queued operation.")
    bindings = {}
    for name in identifiers:
        policy = {key: value for key, value in jobs[name].items() if key not in
                  {"external_last_success", "external_next", "calendar", "label", "retention"}}
        bindings[name] = hashlib.sha256(json.dumps(policy, sort_keys=True).encode()).hexdigest()
    return engine, jobs, bindings


def submit(helper, identifier, encoded):
    sudo_uid, sudo_user = os.environ.get("SUDO_UID", ""), os.environ.get("SUDO_USER", "")
    if os.geteuid() != ROOT or not sudo_uid.isdecimal() or not sudo_user:
        raise Rejected("This backup requires administrator authorization through sudo.")
    user, group = account(sudo_user, int(sudo_uid))
    directory(STATE)
    directory(PROGRESS, group)
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,10924}", encoded):
        raise Rejected("Invalid background backup request.")
    request = helper.parsed_request(base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))
    if request["op"] not in OPERATIONS:
        raise Rejected("This operation cannot use background backup authorization.")
    signal.signal(signal.SIGHUP, signal.SIG_IGN)
    saved = read(STATE / f"{identifier}.json")
    if saved is not None:
        duplicate(helper, user, request, saved)
        return
    # stdout is only an acknowledgement. Once queued, the system manager owns execution.
    with helper.lock(helper.ADMISSION) as admitted, helper.lock(helper.WORK) as idle:
        if not admitted or not idle:
            raise Rejected("A backup operation is already active.")
        saved = read(STATE / f"{identifier}.json")
        if saved is not None:
            duplicate(helper, user, request, saved)
            return
        pointer = read(STATE / "active.json")
        if pointer is not None:
            active = observed(read(STATE / f"{pointer['id']}.json"), helper)
            if active is not None and active["status"] in ACTIVE:
                raise Rejected("A backup is already queued or running.")
        bindings = {} if request["op"] == "create" else job_bindings(request, reject_busy=True)[2]
        record = {"id": identifier, "uid": user.pw_uid, "login": user.pw_name, "request": request,
                  "operation": request["op"], "status": "queued", "stage": "queued",
                  "created_at_ms": helper.now(), "boot_id": helper.BOOT.read_text().strip(), "bindings": bindings}
        write(STATE / f"{identifier}.json", record, exclusive=True)
        write(STATE / "active.json", {"id": identifier})
        persist(record, group, latest=True)
        result = helper.run(["/usr/bin/systemctl", "start", "--no-block", unit(identifier)], timeout=15)
        if result.returncode:
            record.update(status="failed", error="Systemd could not queue the backup worker.",
                          finished_at_ms=helper.now())
            persist(record, group)
        answer(visible(record))


def duplicate(helper, user, request, saved):
    if saved["uid"] != user.pw_uid or saved["request"] != request:
        raise Rejected("This operation ID was already used for another backup.")
    answer(visible(observed(saved, helper)))


def verify_snapshot(helper, config, identifier, snapshot_id):
    listing = helper.run(helper.snapper(config, "--utc", "--csvout", "list", "--type", "single", "--columns",
                                       "number,cleanup,userdata,read-only"), timeout=45)
    if listing.returncode:
        raise Rejected("Snapper could not verify the requested restore point.")
    request_tag = f"nexora_request={identifier}"
    matches = [row for row in csv.DictReader(io.StringIO(listing.stdout))
               if any(tag.strip() == request_tag for tag in (row.get("userdata") or "").split(","))]
    if len(matches) != 1 or not (matches[0].get("number") == str(snapshot_id)
            and matches[0].get("cleanup") != "timeline"
            and matches[0].get("read-only") in {"yes", "true", "1"}):
        raise Rejected("The newly created manual restore point could not be matched to this request.")


def create_snapshot(helper, record, stage):
    config = helper.root_config()
    request = record["request"]
    tags = f"nexora=manual,nexora_request={record['id']}"
    if request["retention"] == "important":
        tags += ",important=yes"
    cleanup = "" if request["retention"] == "permanent" else "number"
    stage("snapshotting")
    result = helper.run(helper.snapper(config, "create", "--type", "single", "--read-only", "--print-number", "--description",
        request["description"], "--cleanup-algorithm", cleanup, "--userdata", tags), timeout=180)
    if result.returncode:
        raise Rejected(f"Snapper reported a snapshot creation failure (exit {result.returncode}).")
    snapshot_id = result.stdout.strip()
    if not re.fullmatch(r"[1-9][0-9]{0,9}", snapshot_id):
        raise Rejected("Snapper did not return a valid snapshot ID.")
    stage("verifying")
    verify_snapshot(helper, config, record["id"], snapshot_id)
    record["snapshot_id"] = int(snapshot_id)
    try:
        helper.run(["/usr/bin/systemctl", "start", "nexora-backup-status.service"], timeout=45)
    except (OSError, subprocess.TimeoutExpired):
        pass


@contextlib.contextmanager
def maintenance_guard(helper):
    with contextlib.ExitStack() as stack:
        for path in map(Path, ("/run/nexora-update-admission.lock", "/run/nexora-update.lock")):
            if path.exists() and not stack.enter_context(helper.lock(path)):
                raise Rejected("A system update is active.")
        if Path("/var/lib/pacman/db.lck").exists():
            raise Rejected("Pacman is busy.")
        yield


def registered(helper, record, stage):
    engine, jobs, bindings = job_bindings(record["request"])
    if bindings != record["bindings"]:
        raise Rejected("A configured source or destination changed. Review the current backup policy.")
    engine.directory(engine.STATE)
    record["results"] = []
    for name in bindings:
        stage("checking_destination")
        outcome = {}
        # Discover's own worker checks the update locks and holds its deployment
        # lock. An outer update lock would make its safety check fail every run.
        guard = contextlib.nullcontext() if jobs[name]["kind"] == "application" else maintenance_guard(helper)
        with guard:
            code = engine.run_job(jobs, name, "run", manual=True, observer=stage, result_record=outcome,
                                 owner=record["id"])
        item = {"id": name, "status": outcome.get("status", "failed")}
        if "artifact" in outcome:
            item["artifact"] = outcome["artifact"]
        if code or outcome.get("verified") is not True:
            item["error"] = outcome.get("error_code", "verification_failed")
        record["results"].append(item)
    errors = {
        "destination_absent": "The backup destination is not mounted.",
        "destination_unavailable": "The backup destination is unavailable.",
        "destination_changed": "The backup destination no longer matches the approved filesystem.",
        "destination_full": "The backup destination has insufficient space.",
        "verification_failed": "The backup artifact could not be verified.",
        "source_changed": "The backup source no longer matches the approved filesystem.",
        "source_unavailable": "The backup source is unavailable.",
        "repository_changed": "The backup repository no longer matches the approved identity.",
    }
    failures = [item for item in record["results"] if "error" in item]
    if failures:
        first = failures[0]
        raise Rejected(f"{jobs[first['id']]['label']}: {errors.get(first['error'], 'The backup worker failed.')}")


def work(helper, identifier):
    if os.geteuid() != ROOT:
        raise Rejected("The background worker requires root.")
    directory(STATE)
    # A unit may begin while the authorized submitter still holds WORK.
    deadline = time.monotonic() + 20
    while True:
        with helper.lock(helper.WORK) as idle:
            if idle:
                return execute(helper, identifier)
        if time.monotonic() >= deadline:
            raise Rejected("The backup worker could not acquire its operation lock.")
        time.sleep(0.15)


def execute(helper, identifier):
    record = read(STATE / f"{identifier}.json")
    if record is None or record["status"] != "queued" or record["boot_id"] != helper.BOOT.read_text().strip():
        raise Rejected("No new authorized backup is queued for this ID.")
    _, group = account(record["login"], record["uid"])
    directory(PROGRESS, group)
    record.update(status="running", started_at_ms=helper.now())
    last_write = None

    def stage(value):
        nonlocal last_write
        if value != last_write:
            record["stage"] = value
            persist(record, group)
            last_write = value

    try:
        stage("checking_destination")
        if record["operation"] == "create":
            with maintenance_guard(helper):
                create_snapshot(helper, record, stage)
        else:
            registered(helper, record, stage)
        record.update(status="succeeded", stage="complete")
    except (Rejected, helper.Unavailable) as exc:
        record.update(status="failed", error=str(exc))
    except (OSError, ValueError, KeyError, subprocess.SubprocessError):
        record.update(status="failed", error="The server could not complete the current backup stage.")
    finally:
        record["finished_at_ms"] = helper.now()
        persist(record, group)
    return 0 if record["status"] == "succeeded" else 1


def main(args, helper):
    command = args[0]
    caller = {key: os.environ[key] for key in ("SUDO_USER", "SUDO_UID") if key in os.environ}
    os.environ.clear()
    os.environ.update({"PATH": "/usr/bin", "LC_ALL": "C.UTF-8", "TZ": "UTC", **caller})
    try:
        if command == "background-status" and len(args) in {1, 2}:
            user, group = account(uid=os.getuid())
            if group not in os.getgroups() + [os.getgid()]:
                raise Rejected("Reconnect SSH to pick up Backup enrollment.")
            directory(PROGRESS, group)
            latest = read(PROGRESS / f"{user.pw_uid}-latest.json") if len(args) == 1 else None
            identifier = args[1] if len(args) == 2 else latest["id"] if latest else None
            if identifier is None:
                answer()
                return 0
            if not ID.fullmatch(identifier):
                raise Rejected("Invalid background backup operation ID.")
            path = PROGRESS / f"{user.pw_uid}-{identifier}.json"
            snapshot = read(path)
            if snapshot is None:
                with helper.lock(helper.ADMISSION) as admitted:
                    if not admitted:
                        raise Rejected("Backup authorization is being recorded. Check status again.")
                    snapshot = read(path)
            snapshot = observed(snapshot, helper)
            answer(visible(snapshot) if snapshot is not None else None)
            return 0
        if len(args) >= 2 and ID.fullmatch(args[1]):
            if command == "background-submit" and len(args) == 3:
                submit(helper, args[1], args[2])
                return 0
            if command == "background-work" and len(args) == 2:
                return work(helper, args[1])
        raise Rejected("Invalid background backup operation.")
    except (Rejected, helper.Unavailable, OSError, KeyError, ValueError, subprocess.SubprocessError) as exc:
        message = str(exc) if isinstance(exc, (Rejected, helper.Unavailable)) else (
            "The background Backup helper or enrolled runtime state could not be verified. Run Backup repair.")
        if command == "background-work":
            print(message, file=sys.stderr)
            return 1
        answer(error=safe_error(message))
        return 0
