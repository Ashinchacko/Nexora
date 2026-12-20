"""Local-only Arch storage provisioning, with immutable authorization and durable state."""

import base64
from contextlib import contextmanager
import fcntl
import grp
import hashlib
import json
import os
from pathlib import Path
import pwd
import re
import stat
import subprocess
import sys
import tempfile
import time
import uuid

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE), str(HERE / "storage" if (HERE / "storage").is_dir() else HERE.parent / "storage")]
from common import StorageError, run
from inventory import discover
from stage import validate_profile, verify_device

STATE = Path("/var/lib/nexora-storage-provision")
RUNTIME = Path("/run/nexora-storage-provision")
ACCOUNT = Path("/etc/nexora/storage-provision-account")
BOOT = Path("/proc/sys/kernel/random/boot_id")
LOCK = Path("/run/nexora-storage.lock")
ID = re.compile(r"[0-9a-f]{32}")
TOKEN = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,47}")
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9 _.-]{0,47}")
DEVICE = re.compile(r"/dev/(?:sd[a-z]+|hd[a-z]+|nvme[0-9]+n[0-9]+|vd[a-z]+|xvd[a-z]+|mmcblk[0-9]+)")
PURPOSES = {"general", "temporary", "application", "media", "backup", "custom"}
SNAPSHOTS = {"skip", "manual", "minimal", "recommended", "advanced", "custom"}
PROFILE = {"single": "dup", "raid1": "raid1", "raid10": "raid10"}
ACTIVE = {"queued", "running"}


def require(condition, description):
    if not condition:
        raise StorageError(description)


def stamp():
    return time.time_ns() // 1_000_000


def boot_id():
    return BOOT.read_text().strip()


def safe_directory(path, mode, group=0):
    path.mkdir(mode=mode, exist_ok=True)
    info = path.lstat()
    require(stat.S_ISDIR(info.st_mode) and info.st_uid == 0 and not info.st_mode & 0o022,
            "Unsafe storage provisioning directory.")
    os.chown(path, 0, group, follow_symlinks=False)
    os.chmod(path, mode)


def read_root_file(path, limit, private=True):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as handle:
        info = os.fstat(fd)
        forbidden = 0o077 if private else 0o022
        require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and not info.st_mode & forbidden,
                "Unsafe storage provisioning record.")
        data = handle.read(limit + 1)
    require(len(data) <= limit, "Storage provisioning record exceeds its limit.")
    return data


def atomic(path, value, *, group=0, mode=0o600, replace=True):
    fd, temporary = tempfile.mkstemp(dir=path.parent, prefix=".pending-")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            json.dump(value, handle, ensure_ascii=True, separators=(",", ":"))
            handle.flush()
            os.fchown(handle.fileno(), 0, group)
            os.fchmod(handle.fileno(), mode)
            os.fsync(handle.fileno())
        if replace:
            os.replace(temporary, path)
        else:
            os.link(temporary, path, follow_symlinks=False)
        directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        Path(temporary).unlink(missing_ok=True)


@contextmanager
def acquire(path, *, wait=False):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
    with os.fdopen(fd, "a") as handle:
        info = os.fstat(fd)
        require(info.st_uid == 0 and stat.S_ISREG(info.st_mode) and not info.st_mode & 0o077,
                "Unsafe storage admission lock.")
        try:
            fcntl.flock(handle.fileno(), fcntl.LOCK_EX if wait else fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise StorageError("Storage administration is already in progress.") from exc
        yield


def account():
    name = read_root_file(ACCOUNT, 128).decode("ascii").strip()
    require(re.fullmatch(r"[a-z_][a-z0-9_-]{0,31}", name), "Invalid enrolled SSH account.")
    user = pwd.getpwnam(name)
    require(1000 <= user.pw_uid < 65534 and name != "nexora", "Invalid enrolled SSH account.")
    return user


def clean(value, limit=160):
    return "".join(char if char.isprintable() else "?" for char in str(value))[:limit]


def drive_id(disk):
    physical = re.sub(r"[^0-9a-z]", "", disk.identity[3].lower().removeprefix("0x"))
    return hashlib.sha256((physical or disk.path).encode()).hexdigest()[:32]


def revision(disk):
    return hashlib.sha256(repr(disk).encode()).hexdigest()


def discover_disks():
    return [disk for disk in discover(reserved_label=None) if DEVICE.fullmatch(disk.path)]


def public_drive(disk):
    reasons = list(disk.reasons)
    if not reasons and not disk.mounts:
        try:
            check_backup_references([disk])
            check_inactive_btrfs([disk])
        except (StorageError, OSError, ValueError, KeyError) as exc:
            reasons.append(clean(exc))
    return {"id": drive_id(disk), "revision": revision(disk), "device": disk.path,
            "model": clean(disk.model), "serial": clean(disk.serial), "bytes": disk.size,
            "signatures": [clean(value) for value in disk.signatures[:32]],
            "mounts": [clean(value) for value in disk.mounts[:12]],
            "reasons": [clean(value) for value in reasons[:16]]}


def state_path(identifier):
    return STATE / (identifier + ".json")


def read_job(identifier):
    return json.loads(read_root_file(state_path(identifier), 32_768))


def existing_jobs():
    for item in sorted(STATE.iterdir()):
        if ID.fullmatch(item.stem) and item.suffix == ".json":
            yield read_job(item.stem)


def observed_status(job):
    if job["status"] not in ACTIVE:
        return job
    if job["boot"] == boot_id():
        if stamp() - job["updated"] < 20_000:
            return job
        check = subprocess.run(["/usr/bin/systemctl", "show", "--property=ActiveState", "--value",
                                unit(job["id"])], text=True, capture_output=True, timeout=5)
        if check.returncode or check.stdout.strip() not in {"inactive", "failed"}:
            return job
    return {**job, "status": "interrupted", "error": "Server operation interrupted. Review completed stages before retrying."}


def unit(identifier):
    return f"nexora-storage-provision@{identifier}.service"


def publish(*, scan=False):
    group = grp.getgrnam("nexora-storage-provision").gr_gid
    safe_directory(RUNTIME, 0o750, group)
    inventory = RUNTIME / "inventory.json"
    try:
        data = json.loads(read_root_file(inventory, 500_000, private=False))
    except FileNotFoundError:
        data = {"drives": [], "at": 0, "error": "Waiting for storage inventory."}
    if scan and stamp() - data["at"] >= 25_000:
        try:
            from maintenance import inspect_arrays
            disks = discover_disks()
            require(len(disks) <= 64, "Too many drives for bounded provisioning inventory.")
            data = {"drives": [public_drive(disk) for disk in disks], "at": stamp(), "error": None}
            try:
                data["arrays"] = inspect_arrays()
            except (StorageError, OSError, ValueError, LookupError, subprocess.SubprocessError):
                data["arrays"] = []
            try:
                from decommission_inventory import review_arrays
                candidates = review_arrays()
                # Worker-only proofs remain in the root-owned job record.
                fields = ("uuid", "name", "profile", "mount", "mounts", "total_bytes", "used_bytes",
                          "subvolume_count", "snapshot_count", "dependencies", "blockers", "review_id")
                data["deletion_candidates"] = [
                    {**{key: candidate[key] for key in fields if key in candidate},
                      "members": [{key: member[key] for key in ("path", "model", "serial", "size_bytes")}
                                 for member in candidate.get("members", [])]}
                    for candidate in candidates
                ]
            except (StorageError, OSError, ValueError, LookupError, subprocess.SubprocessError):
                data["deletion_candidates"] = []
        except (StorageError, OSError, ValueError, KeyError) as exc:
            data = {"drives": [], "at": stamp(), "error": clean(exc)}
        atomic(inventory, data, group=group, mode=0o640)
    jobs = sorted(map(observed_status, existing_jobs()), key=lambda job: job["created"], reverse=True)
    visible = ("id", "name", "target", "profile", "purpose", "stage", "status", "error", "finished",
               "fsid", "total", "available", "data_path", "completed", "format_started",
               "operation", "uuid", "released", "erasing_member", "change_started", "erase_started")
    data.update(version=1, account=account().pw_name,
                jobs=[{key: job[key] for key in visible if key in job} for job in jobs[:24]])
    atomic(RUNTIME / "status.json", data, group=group, mode=0o640)


def decode_request(payload):
    require(isinstance(payload, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,8192}", payload), "Invalid request encoding.")
    return json.loads(base64.b64decode(payload + "=" * (-len(payload) % 4), altchars=b"-_", validate=True))


def parse_request(payload):
    plan = decode_request(payload)
    fields = {"id", "name", "label", "target", "subvolume", "profile", "purpose", "snapshot",
              "calendar", "daily", "weekly", "monthly", "devices", "erase", "confirmation", "reviewed_at"}
    require(isinstance(plan, dict) and plan.keys() == fields, "Invalid provisioning fields.")
    for key, pattern in (("id", ID), ("name", NAME), ("label", TOKEN), ("subvolume", TOKEN)):
        require(isinstance(plan[key], str) and pattern.fullmatch(plan[key]), f"Invalid provisioning {key}.")
    require(isinstance(plan["target"], str) and plan["target"].startswith("/Storage/")
            and TOKEN.fullmatch(plan["target"][9:]), "Choose a direct storage directory under /Storage.")
    require(plan["name"] == plan["name"].strip() and plan["confirmation"] == plan["name"]
            and type(plan["erase"]) is bool, "Type the exact storage name to confirm.")
    require(plan["label"].casefold() != "general_storage", "The installer reserves that storage label.")
    for key, options in (("profile", PROFILE), ("purpose", PURPOSES), ("snapshot", SNAPSHOTS)):
        require(isinstance(plan[key], str) and plan[key] in options, f"Invalid {key}.")
    require(type(plan["reviewed_at"]) is int and -10_000 <= stamp() - plan["reviewed_at"] <= 180_000,
            "The drive review expired. Refresh storage and review the selection again.")
    devices = plan["devices"]
    require(isinstance(devices, list) and 1 <= len(devices) <= 16, "Select between one and sixteen drives.")
    for device in devices:
        require(isinstance(device, dict) and device.keys() == {"id", "revision"}
                and isinstance(device["id"], str) and ID.fullmatch(device["id"])
                and isinstance(device["revision"], str) and re.fullmatch(r"[0-9a-f]{64}", device["revision"]),
                "Invalid immutable drive identity.")
    require(len({entry["id"] for entry in devices}) == len(devices), "A drive was selected more than once.")
    count = len(devices)
    require({"single": count == 1, "raid1": count >= 2, "raid10": count >= 4 and count % 2 == 0}[plan["profile"]],
            "Select the required number of drives for this profile.")
    calendar = plan["calendar"]
    require(calendar is None or isinstance(calendar, str) and 0 < len(calendar) <= 96 and calendar.isascii()
            and calendar.isprintable(), "Invalid snapshot schedule.")
    require(all(plan[key] is None or type(plan[key]) is int and 0 <= plan[key] <= 200
                for key in ("daily", "weekly", "monthly")), "Invalid snapshot retention.")
    return plan


def selected_disks(plan, disks):
    from collections import Counter
    identities = Counter(map(drive_id, disks))
    by_id = {drive_id(disk): disk for disk in disks}
    chosen = []
    for entry in plan["devices"]:
        disk = by_id.get(entry["id"])
        require(disk is not None and identities[entry["id"]] == 1 and revision(disk) == entry["revision"],
                "A selected device, signature or dependency changed. Review again.")
        require(not disk.reasons and not disk.mounts, "A selected device is protected or in use.")
        require(disk.size >= 256 * 1024 * 1024, "A selected drive is too small for provisioning.")
        require(not disk.signatures or plan["erase"], "Acknowledge existing partitions and signatures first.")
        chosen.append(disk)
    return chosen


def check_other_namespaces(disks):
    numbers = {dict(metadata)["maj:min"] for disk in disks for _, metadata, _, _ in disk.identity[4]}
    names = {"/dev/" + name for disk in disks for name, _, _, _ in disk.identity[4]}
    seen = set()
    for process in Path("/proc").iterdir():
        if not process.name.isdecimal():
            continue
        try:
            for descriptor in (process / "fd").iterdir():
                try:
                    info = descriptor.stat()
                except (FileNotFoundError, ProcessLookupError):
                    continue
                if stat.S_ISBLK(info.st_mode):
                    number = f"{os.major(info.st_rdev)}:{os.minor(info.st_rdev)}"
                    require(number not in numbers, "An application has a selected block device open.")
            key = (process / "ns/mnt").stat().st_ino
            if key in seen:
                continue
            rows = (process / "mountinfo").read_text().splitlines()
        except (FileNotFoundError, ProcessLookupError):
            continue
        for row in rows:
            left, right = row.split(" - ", 1)
            source = right.split()[1]
            require(left.split()[2] not in numbers
                    and (not source.startswith("/dev/") or os.path.realpath(source) not in names),
                    "A selected drive is mounted in a host mount namespace.")
        seen.add(key)


def check_backup_references(disks):
    """Protect enrolled backup sources and destinations even when currently unmounted."""
    paths = (Path("/etc/nexora/backup-jobs.json"),)
    for path in paths:
        try:
            policy = json.loads(read_root_file(path, 128_000))
        except FileNotFoundError:
            continue
        require(isinstance(policy.get("jobs"), list), "Existing backup policy could not be verified.")
        uuids = {job[key]["uuid"].casefold() for job in policy["jobs"]
                 for key in ("source_identity", "destination_identity")}
        for disk in disks:
            for _, metadata, _, probes in disk.identity[4]:
                tags = {dict(metadata)["uuid"].casefold(), *(item[2].casefold() for item in probes)}
                require(not uuids.intersection(tags), "A selected drive is registered with Backup.")


def check_inactive_btrfs(disks):
    for disk in disks:
        for node, metadata, _, probes in disk.identity[4]:
            if dict(metadata)["fstype"] == "btrfs" or any(probe[0] == "btrfs" for probe in probes):
                details = run("btrfs", "inspect-internal", "dump-super", "/dev/" + node)
                count = re.findall(r"^num_devices\s+(\d+)$", details, re.M)
                require(count == ["1"], "A selected drive contains an existing Btrfs array or unresolved member.")


def preflight(plan, *, current_id=None):
    from mounting import check_target
    from snapshots import preflight_snapshots
    selected = selected_disks(plan, discover_disks())
    keys = {item["id"] for item in plan["devices"]}
    for stored in map(observed_status, existing_jobs()):
        if stored["id"] == current_id:
            continue
        require(stored["status"] not in ACTIVE, "A provisioning job is already active.")
        uncertain = stored["status"] in {"failed", "partial", "interrupted"} and stored.get("format_started")
        if uncertain or stored["status"] == "succeeded":
            other = stored["plan"]
            require(not any(plan[key].casefold() == other[key].casefold() for key in ("name", "label", "target")),
                    "This storage name, label or mount path is already reserved.")
        if uncertain:
            require(not keys.intersection(item["id"] for item in stored["plan"]["devices"]),
                    "A drive needs administrator review after earlier formatting began.")
    check_target(plan)
    preflight_snapshots(plan)
    check_other_namespaces(selected)
    check_backup_references(selected)
    check_inactive_btrfs(selected)
    return selected


def summary(plan, disks):
    print(f"\n{plan['profile']} · {plan['label']} · {plan['target']} · subvolume {plan['subvolume']}")
    print(f"Write access: {plan['account']} · Purpose: {plan['purpose']} · Snapshots: {plan['snapshot']}")
    if plan["snapshot"] == "custom":
        print(f"Schedule: {plan['calendar']} · Retention: {plan['daily']}/{plan['weekly']}/{plan['monthly']}")
    for disk in disks:
        print(f"{disk.path} · {clean(disk.model)} · {clean(disk.serial)} · {disk.size} bytes")
        for signature in disk.signatures:
            print(f"  {clean(signature)}")
    print("All existing data on the selected drives will be permanently erased.")


def submit(payload):
    user = account()
    require(sys.stdin.isatty() and os.environ.get("SUDO_USER") == user.pw_name
            and os.environ.get("SUDO_UID") == str(user.pw_uid), "Authorize with interactive sudo as the enrolled account.")
    request = decode_request(payload)
    if isinstance(request, dict) and "delete" in request:
        submit_delete(request, user.pw_name)
        return
    if isinstance(request, dict) and "scrub" in request:
        submit_scrub(request)
        return
    plan = parse_request(payload)
    plan["account"] = user.pw_name
    selected = selected_disks(plan, discover_disks())
    summary(plan, selected)
    require(input(f"Type {plan['name']} to authorize this exact configuration: ") == plan["name"],
            "Storage initialization was cancelled.")
    with acquire(LOCK):
        require(not state_path(plan["id"]).exists(), "This operation was already submitted. Check its recorded status.")
        require(stamp() - plan["reviewed_at"] <= 180_000, "The drive review expired. Refresh and review again.")
        preflight(plan)
        record = {**{key: plan[key] for key in ("id", "name", "target", "profile", "purpose")},
                  "plan": plan, "status": "queued", "stage": "validation", "completed": [],
                  "boot": boot_id(), "created": stamp(), "updated": stamp(), "format_started": False}
        atomic(state_path(plan["id"]), record, replace=False)
        try:
            run("systemctl", "start", "--no-block", unit(plan["id"]))
        except StorageError:
            record.update(status="failed", stage="queue", error="Systemd could not accept this provisioning job.",
                          finished=stamp())
            atomic(state_path(plan["id"]), record)
            raise
        print(f"Storage job accepted: {plan['id']}. Return to Storage to follow progress.")


def validate_delete_request(request):
    require(request.keys() == {"id", "delete", "review", "reviewed_at"}, "Invalid RAID deletion request.")
    identifier, fsid, token = request["id"], request["delete"], request["review"]
    require(isinstance(identifier, str) and ID.fullmatch(identifier)
            and isinstance(fsid, str) and re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", fsid)
            and isinstance(token, str) and re.fullmatch(r"[0-9a-f]{64}", token),
            "Invalid RAID deletion identity.")
    require(type(request["reviewed_at"]) is int and -10_000 <= stamp() - request["reviewed_at"] <= 180_000,
            "The RAID deletion review expired. Return to Storage and review again.")
    return identifier, fsid, token


def submit_delete(request, username):
    from decommission_inventory import inspect_array

    identifier, fsid, token = validate_delete_request(request)
    require(not state_path(identifier).exists(), "This operation was already submitted. Read its original status.")
    review = inspect_array(fsid)
    require(review.get("review_id") == token and not review.get("blockers"),
            "The RAID or its dependencies changed. Return to Storage for a fresh review.")
    print(f"Delete {clean(review['name'])} · {clean(review['profile'])} · {clean(review['mount'])} · {fsid}")
    for member in review["members"]:
        print(f"  {member['path']} · {clean(member['model'])} · serial {clean(member['serial'])}")
    print(f"Files, subvolumes and local snapshots will lose normal access. "
          f"{review.get('snapshot_count', 0)} local snapshot(s) recorded.")
    print("This removes Btrfs signatures. It does not securely erase the physical data.")
    for dependency in review.get("dependencies", []):
        print("  " + clean(dependency))
    require(input(f"Type {clean(review['name'])} to authorize this deletion: ") == review["name"],
            "RAID deletion was cancelled.")
    with acquire(LOCK):
        validate_delete_request(request)
        require(not state_path(identifier).exists(), "This operation was already submitted. Read its original status.")
        for existing in map(observed_status, existing_jobs()):
            require(existing["status"] not in ACTIVE, "Wait for the active storage operation to finish.")
            require(not (existing.get("operation") == "delete" and existing.get("uuid") == fsid
                         and existing.get("change_started")),
                    "An earlier deletion already changed this array. Review its record before continuing.")
        reviewed = inspect_array(fsid)
        require(reviewed.get("review_id") == token and not reviewed.get("blockers"),
                "The RAID or its dependencies changed before admission.")
        record = {"id": identifier, "operation": "delete", "uuid": fsid, "fsid": fsid, "account": username,
                  "name": reviewed["name"], "target": reviewed["mount"], "profile": reviewed["profile"],
                  "review": reviewed, "status": "queued", "stage": "validation", "completed": [], "released": [],
                  "boot": boot_id(), "created": stamp(), "updated": stamp(), "change_started": False, "erase_started": False}
        require(len(json.dumps(record, ensure_ascii=True)) < 26_000, "The RAID review exceeds the durable job limit.")
        atomic(state_path(identifier), record, replace=False)
        try:
            run("systemctl", "start", "--no-block", unit(identifier))
        except StorageError:
            record.update(status="failed", stage="queue", error="Systemd could not accept this deletion job.",
                          finished=stamp())
            atomic(state_path(identifier), record)
            raise
        print(f"RAID deletion job accepted: {identifier}. Return to Storage to follow the original job.")


def work_delete(job, progress, save):
    from decommission import run_job

    try:
        require(account().pw_name == job["account"], "Storage provisioning enrollment changed.")
        run_job(job, progress, save)
        require(job["released"] == [member["path"] for member in job["review"]["members"]],
                "The deletion did not verify every reviewed member.")
        job["status"] = "succeeded"
    except (RuntimeError, OSError, ValueError, LookupError, subprocess.SubprocessError) as exc:
        job.update(status="partial" if job.get("change_started") else "failed", error=clean(exc, 450))
        print(job["error"], file=sys.stderr)
    finally:
        job["finished"] = stamp()
        save()
    return 0 if job["status"] == "succeeded" else 1


def submit_scrub(request):
    from maintenance import authorized_target, scrub
    require(request.keys() == {"scrub", "uuid", "target", "reviewed_at"}, "Invalid scrub request.")
    action, fsid, path = request["scrub"], request["uuid"], request["target"]
    require(isinstance(action, str) and action in {"start", "cancel"} and isinstance(fsid, str)
            and isinstance(path, str), "Invalid scrub request.")
    require(type(request["reviewed_at"]) is int and -10_000 <= stamp() - request["reviewed_at"] <= 180_000,
            "The maintenance review expired. Refresh storage and review again.")
    authorized_target(fsid, path)
    phrase = "START SCRUB" if action == "start" else "CANCEL SCRUB"
    print(f"{phrase} for {path} ({fsid}).")
    if action == "start":
        print("This runs a verification scrub with Btrfs repair disabled.")
    require(input(f"Type {phrase} to confirm: ") == phrase, "Scrub request was cancelled.")
    require(stamp() - request["reviewed_at"] <= 180_000, "The maintenance review expired.")
    authorized_target(fsid, path)
    if action == "start":
        run("systemd-run", "--no-block", "--collect", f"--unit=nexora-storage-scrub-{fsid}",
            "--property=Type=exec", "--property=NoNewPrivileges=yes", "--",
            "/usr/bin/python3", "-I", "-B", str(HERE / "engine.py"), "scrub-work", fsid, path)
    else:
        scrub(fsid, path, "cancel")
    print("Scrub request accepted. Return to Storage to check the recorded result.")


def format_filesystem(plan, disks):
    paths = [disk.path for disk in disks]
    profile = plan["profile"]
    flags = ["mkfs.btrfs", "-K", "-d", profile, "-m", PROFILE[profile], "-L", plan["label"]]
    if plan["erase"] and any(disk.signatures for disk in disks):
        flags.append("-f")
    run(*flags, "--", *paths)
    run("btrfs", "device", "scan", *paths)
    run("udevadm", "settle", "--timeout=30")
    identifiers, members = set(), set()
    for path in paths:
        values = dict(line.split("=", 1) for line in
                      run("blkid", "-p", "-o", "export", "--", path).splitlines() if "=" in line)
        require(values.get("TYPE") == "btrfs" and values.get("LABEL") == plan["label"],
                "A selected device did not report the expected Btrfs filesystem.")
        identifiers.add(str(uuid.UUID(values["UUID"])))
        members.add(str(uuid.UUID(values["UUID_SUB"])))
    require(len(identifiers) == 1 and len(members) == len(paths), "Btrfs member UUID verification failed.")
    return identifiers.pop(), paths


def work(identifier):
    from mounting import complete_mount
    from snapshots import configure_snapshots
    with acquire(LOCK, wait=True):
        job = read_job(identifier)
        require(job["status"] == "queued" and job["boot"] == boot_id() and stamp() - job["created"] <= 180_000,
                "This authorization is expired or already used.")
        job["status"] = "running"

        def save():
            job["updated"] = stamp()
            atomic(state_path(identifier), job)

        def progress(stage):
            if job["stage"] != stage:
                job["completed"].append(job["stage"])
            job["stage"] = stage
            save()

        save()
        if job.get("operation") == "delete":
            return work_delete(job, progress, save)
        plan = job["plan"]
        try:
            require(account().pw_name == plan["account"], "Provisioning enrollment changed.")
            disks = preflight(plan, current_id=identifier)
            if plan["profile"] != "single":
                validate_profile(plan["profile"], disks)
                disks = selected_disks(plan, discover_disks())
                check_other_namespaces(disks)
            for disk in disks:
                verify_device(disk)
            job["format_started"] = True
            progress("format")
            try:
                for disk in disks:
                    verify_device(disk)
            except (StorageError, OSError):
                job["format_started"] = False
                raise
            filesystem, paths = format_filesystem(plan, disks)
            job["fsid"] = filesystem
            save()
            result = complete_mount(plan, filesystem, paths, progress)
            job.update(result)
            if plan["snapshot"] != "skip":
                progress("snapshot")
                configure_snapshots(plan, filesystem)
            progress("complete")
            job["status"] = "succeeded"
        except (RuntimeError, OSError, ValueError, LookupError, subprocess.SubprocessError) as exc:
            job.update(status="partial" if job["format_started"] else "failed", error=clean(exc, 450))
            print(job["error"], file=sys.stderr)
        finally:
            job["finished"] = stamp()
            save()
        return 0 if job["status"] == "succeeded" else 1


def main(args):
    require(os.geteuid() == 0, "Root authorization is required.")
    os.umask(0o077)
    # Keep only the caller metadata supplied by sudo for the interactive check.
    caller = {key: os.environ[key] for key in ("SUDO_USER", "SUDO_UID") if key in os.environ}
    os.environ.clear()
    os.environ.update({"PATH": "/usr/bin", "LC_ALL": "C.UTF-8", **caller})
    safe_directory(STATE, 0o700)
    if args == ["report"]:
        with acquire(STATE / "report.lock"):
            publish(scan=True)
        return 0
    if len(args) == 2 and args[0] == "submit":
        submit(args[1])
        return 0
    if len(args) == 2 and args[0] == "work" and ID.fullmatch(args[1]):
        return work(args[1])
    if len(args) == 3 and args[0] == "scrub-work":
        from maintenance import scrub
        scrub(args[1], args[2], "start")
        return 0
    raise StorageError("Invalid storage provisioning operation.")


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv[1:]))
    except (RuntimeError, OSError, ValueError, LookupError, EOFError, subprocess.SubprocessError) as failure:
        sys.exit("Storage provisioning stopped: " + clean(failure, 450))
