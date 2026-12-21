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
STORAGE_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
RESERVED_NAMES = {"General_Storage", "main"}
DEVICE = re.compile(r"/dev/(?:sd[a-z]+|hd[a-z]+|nvme[0-9]+n[0-9]+|vd[a-z]+|xvd[a-z]+|mmcblk[0-9]+)")
PURPOSES = {"general", "temporary", "application", "media", "backup", "custom"}
PROFILE = {"single": "dup", "raid0": "raid0", "raid1": "raid1", "raid10": "raid10"}
ACTIVE = {"queued", "running"}
DELETION_REVIEW_TTL = 180_000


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
    return hardware_id(disk.identity[3], disk.path)


def hardware_id(identity, path):
    physical = re.sub(r"[^0-9a-z]", "", identity.lower().removeprefix("0x"))
    return hashlib.sha256((physical or path).encode()).hexdigest()[:32]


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


def reserved_job_plans(jobs):
    deleted = {job.get("uuid") for job in jobs
               if job.get("operation") in ("delete", "remove") and job["status"] == "succeeded"}
    for job in jobs:
        if job.get("operation") not in {None, "create"}:
            continue
        uncertain = job["status"] in {"failed", "partial", "interrupted"} and job.get("format_started")
        if uncertain or job["status"] == "succeeded" and job.get("fsid") not in deleted:
            yield job["plan"], bool(uncertain)


def unfinished_decommission_members(jobs):
    return {hardware_id(member["stable_id"], member["path"])
            for job in jobs if job.get("operation") in ("delete", "remove")
            and job["status"] != "succeeded" and job.get("change_started")
            for member in job["review"]["members"]}


def unfinished_wipe_drives(jobs):
    return {job["drive"]["id"] for job in jobs if job.get("operation") == "wipe"
            and job["status"] != "succeeded" and job.get("erase_started")}


def public_deletion_review(review):
    fields = ("uuid", "name", "profile", "mount", "mounts", "total_bytes", "used_bytes",
              "subvolume_count", "snapshot_count", "dependencies", "blockers", "review_id", "fstab_mounts")
    return {**{key: review[key] for key in fields if key in review},
            "members": [{key: member[key] for key in ("path", "model", "serial", "size_bytes")}
                        for member in review.get("members", [])]}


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
            from mounting import unavailable_names
            disks = discover_disks()
            require(len(disks) <= 64, "Too many drives for bounded provisioning inventory.")
            data = {"drives": [public_drive(disk) for disk in disks], "at": stamp(), "error": None,
                    "unavailable_names": sorted(unavailable_names())[:256]}
            try:
                data["arrays"] = inspect_arrays()
            except (StorageError, OSError, ValueError, LookupError, subprocess.SubprocessError):
                data["arrays"] = []
            try:
                from decommission_inventory import review_arrays
                candidates = review_arrays()
                data["deletion_candidates"] = [public_deletion_review(candidate) for candidate in candidates]
            except (StorageError, OSError, ValueError, LookupError, subprocess.SubprocessError):
                data["deletion_candidates"] = []
        except (StorageError, OSError, ValueError, KeyError) as exc:
            data = {"drives": [], "at": stamp(), "error": clean(exc)}
        atomic(inventory, data, group=group, mode=0o640)
    jobs = sorted(map(observed_status, existing_jobs()), key=lambda job: job["created"], reverse=True)
    visible = ("id", "name", "target", "profile", "purpose", "stage", "status", "error", "finished",
               "fsid", "total", "available", "data_path", "completed", "format_started",
               "operation", "uuid", "released", "erasing_member", "change_started", "erase_started")
    unavailable_names = set(data.get("unavailable_names", [])) | RESERVED_NAMES
    unavailable_names.update(plan["name"] for plan, _ in reserved_job_plans(jobs))
    uncertain_members = unfinished_decommission_members(jobs)
    uncertain_wipes = unfinished_wipe_drives(jobs)
    for drive in data["drives"]:
        if drive["id"] in uncertain_members:
            drive["reasons"] = [*drive["reasons"][:15], "An unfinished RAID deletion requires administrator review."]
        if drive["id"] in uncertain_wipes:
            drive["reasons"] = [*drive["reasons"][:15], "An unfinished drive wipe requires administrator review."]
    data.update(version=1, account=account().pw_name, auth_background=True, wipe_drive=True, remove_standalone=True,
                deletion_preflight=True,
                unavailable_names=sorted(unavailable_names, key=lambda value: (value.casefold(), value))[:256],
                jobs=[{key: job[key] for key in visible if key in job} for job in jobs[:24]])
    atomic(RUNTIME / "status.json", data, group=group, mode=0o640)


def decode_request(payload):
    require(isinstance(payload, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,8192}", payload), "Invalid request encoding.")
    return json.loads(base64.b64decode(payload + "=" * (-len(payload) % 4), altchars=b"-_", validate=True))


def parse_request(payload, *, compact_only=False):
    plan = decode_request(payload)
    compact = {"id", "name", "profile", "drives", "erase", "reviewed_at", "confirm"}
    legacy = {"id", "name", "label", "target", "subvolume", "profile", "purpose", "snapshot",
              "calendar", "daily", "weekly", "monthly", "devices", "erase", "confirmation", "reviewed_at"}
    require(isinstance(plan, dict), "Invalid provisioning fields.")
    if plan.keys() == compact:
        name, identifier = plan["name"], plan["id"]
        require(isinstance(name, str) and STORAGE_NAME.fullmatch(name),
                "Use a storage name with letters, numbers, underscores or hyphens.")
        require(isinstance(identifier, str) and ID.fullmatch(identifier), "Invalid operation ID.")
        require(plan.pop("confirm") == name, "Type the exact storage name to confirm.")
        plan.update(label=name, target=f"/Storage/{name}", subvolume=f"volume-{identifier}",
                    devices=plan.pop("drives"))
    else:
        require(not compact_only and plan.keys() == legacy, "Invalid provisioning fields.")
        for key, pattern in (("id", ID), ("name", NAME), ("label", TOKEN), ("subvolume", TOKEN)):
            require(isinstance(plan[key], str) and pattern.fullmatch(plan[key]), f"Invalid provisioning {key}.")
        require(isinstance(plan["target"], str) and plan["target"].startswith("/Storage/")
                and TOKEN.fullmatch(plan["target"][9:]), "Choose a direct storage directory under /Storage.")
        require(plan["confirmation"] == plan["name"], "Type the exact storage name to confirm.")
        require(plan["snapshot"] == "skip" and all(plan[key] is None for key in ("calendar", "daily", "weekly", "monthly")),
                "Data-drive backup and snapshot registration are no longer supported. Refresh the storage helper and app.")
        require(isinstance(plan["purpose"], str) and plan["purpose"] in PURPOSES, "Invalid purpose.")
    require(not {plan["name"].casefold(), plan["label"].casefold(), plan["target"][9:].casefold()}
            .intersection(name.casefold() for name in RESERVED_NAMES), "The installer reserves that storage name.")
    require(type(plan["erase"]) is bool, "Invalid signature acknowledgement.")
    require(isinstance(plan["profile"], str) and plan["profile"] in PROFILE, "Invalid RAID profile.")
    check_review_age(plan["reviewed_at"], "The drive review expired. Refresh storage and review the selection again.")
    devices = plan["devices"]
    require(isinstance(devices, list) and 1 <= len(devices) <= 16, "Select between one and sixteen drives.")
    for device in devices:
        require(isinstance(device, dict) and device.keys() == {"id", "revision"}
                and isinstance(device["id"], str) and ID.fullmatch(device["id"])
                and isinstance(device["revision"], str) and re.fullmatch(r"[0-9a-f]{64}", device["revision"]),
                "Invalid immutable drive identity.")
    require(len({entry["id"] for entry in devices}) == len(devices), "A drive was selected more than once.")
    count = len(devices)
    valid_count = {"single": count == 1, "raid0": count >= 1, "raid1": count >= 2, "raid10": count >= 3}
    require(valid_count[plan["profile"]], "Select the required number of drives for this profile.")
    return plan


def check_review_age(value, message):
    require(type(value) is int and -10_000 <= stamp() - value <= 180_000, message)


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
    selected = selected_disks(plan, discover_disks())
    keys = {item["id"] for item in plan["devices"]}
    stored = [observed_status(job) for job in existing_jobs() if job["id"] != current_id]
    require(not any(job["status"] in ACTIVE for job in stored), "A storage job is already active.")
    require(not keys.intersection(unfinished_decommission_members(stored)),
            "A selected drive belongs to an unfinished RAID deletion. Review the original job.")
    require(not keys.intersection(unfinished_wipe_drives(stored)),
            "A selected drive has an unfinished wipe. Review the original job.")
    for other, uncertain in reserved_job_plans(stored):
        require(not any(plan[key].casefold() == other[key].casefold() for key in ("name", "label", "target")),
                "This storage name, label or mount path is already reserved.")
        if uncertain:
            require(not keys.intersection(item["id"] for item in other["devices"]),
                    "A drive needs administrator review after earlier formatting began.")
    check_target(plan)
    check_other_namespaces(selected)
    check_backup_references(selected)
    check_inactive_btrfs(selected)
    return selected


def summary(plan, disks):
    print(f"\n{plan['profile']} · {plan['label']} · {plan['target']} · subvolume {plan['subvolume']}")
    print(f"Write access: {plan['account']}")
    for disk in disks:
        print(f"{disk.path} · {clean(disk.model)} · {clean(disk.serial)} · {disk.size} bytes")
        for signature in disk.signatures:
            print(f"  {clean(signature)}")
    print("All existing data on the selected drives will be permanently erased.")


def submit(payload, *, background=False):
    user = account()
    require(sys.stdin.isatty() != background and os.environ.get("SUDO_USER") == user.pw_name
            and os.environ.get("SUDO_UID") == str(user.pw_uid), "Authorize with interactive sudo as the enrolled account.")
    request = decode_request(payload)
    if isinstance(request, dict) and "inspect_delete" in request:
        require(background, "Storage inspection requires dedicated SSH authorization.")
        inspect_deletion(request, user.pw_name)
        return
    if isinstance(request, dict) and ("delete" in request or "remove" in request or "delete_storage" in request):
        submit_delete(request, user.pw_name, background=background)
        return
    if isinstance(request, dict) and "scrub" in request:
        submit_scrub(request, user.pw_name, background=background)
        return
    if isinstance(request, dict) and "wipe" in request:
        submit_wipe(request, user.pw_name, background=background)
        return
    plan = parse_request(payload, compact_only=background)
    plan["account"] = user.pw_name
    if not background:
        summary(plan, selected_disks(plan, discover_disks()))
        require(input(f"Type {plan['name']} to authorize this exact configuration: ") == plan["name"],
                "Storage initialization was cancelled.")
    with acquire(LOCK):
        require(not state_path(plan["id"]).exists(), "This operation was already submitted. Check its recorded status.")
        check_review_age(plan["reviewed_at"], "The drive review expired. Refresh and review again.")
        preflight(plan)
        record = {**{key: plan[key] for key in ("id", "name", "target", "profile")}, "operation": "create",
                  "plan": plan, "status": "queued", "stage": "validation", "completed": [],
                  "boot": boot_id(), "created": stamp(), "updated": stamp(), "format_started": False}
        queue_job(record)
    announce_job(plan["id"], background, "Storage job")


def queue_job(record):
    identifier = record["id"]
    atomic(state_path(identifier), record, replace=False)
    try:
        run("systemctl", "start", "--no-block", unit(identifier))
    except StorageError:
        record.update(status="failed", stage="queue", error="Systemd could not accept this storage job.",
                      finished=stamp())
        atomic(state_path(identifier), record)
        raise


def announce_job(identifier, background, label):
    if background:
        print(json.dumps({"id": identifier, "status": "queued"}, separators=(",", ":")))
    else:
        print(f"{label} accepted: {identifier}. Return to Storage to follow the original request.")


def preflight_wipe(approved, confirmation, *, current_id=None):
    selected = selected_disks({"devices": [approved], "erase": True}, discover_disks())
    disk = selected[0]
    require(disk.path == confirmation and disk.signatures, "Review the exact drive and its existing signatures.")
    stored = [observed_status(job) for job in existing_jobs() if job["id"] != current_id]
    require(not any(job["status"] in ACTIVE for job in stored), "A storage job is already active.")
    protected = unfinished_decommission_members(stored) | unfinished_wipe_drives(stored)
    for plan, uncertain in reserved_job_plans(stored):
        if uncertain:
            protected.update(entry["id"] for entry in plan["devices"])
    require(approved["id"] not in protected, "Inspect the unfinished operation for this drive first.")
    check_other_namespaces(selected)
    check_backup_references(selected)
    check_inactive_btrfs(selected)
    verify_device(disk)
    return disk


def submit_wipe(request, username, *, background):
    require(background and request.keys() == {"id", "wipe", "confirm", "reviewed_at"},
            "Invalid drive wipe authorization.")
    identifier, drive, confirmation = request["id"], request["wipe"], request["confirm"]
    require(isinstance(identifier, str) and ID.fullmatch(identifier)
            and isinstance(confirmation, str) and DEVICE.fullmatch(confirmation)
            and isinstance(drive, dict) and drive.keys() == {"id", "revision"}
            and isinstance(drive["id"], str) and ID.fullmatch(drive["id"])
            and isinstance(drive["revision"], str) and re.fullmatch(r"[0-9a-f]{64}", drive["revision"]),
            "Invalid reviewed wipe identity.")
    with acquire(LOCK):
        require(not state_path(identifier).exists(), "This operation was already submitted. Read its original status.")
        check_review_age(request["reviewed_at"], "The drive review expired. Refresh and review again.")
        disk = preflight_wipe(drive, confirmation)
        queue_job({"id": identifier, "operation": "wipe", "name": "Wipe drive", "target": disk.path,
                   "account": username, "drive": drive, "status": "queued", "stage": "validation", "completed": [],
                   "boot": boot_id(), "created": stamp(), "updated": stamp(), "erase_started": False, "released": []})
    announce_job(identifier, background, "Drive wipe")


def work_wipe(job, progress, save):
    from wiping import wipe_disk

    def mark_started():
        if not job["erase_started"]:
            job["erase_started"] = True
            progress("signatures")

    try:
        require(account().pw_name == job["account"] and not job["erase_started"],
                "The drive wipe authorization is invalid or has already been used.")
        disk = preflight_wipe(job["drive"], job["target"], current_id=job["id"])
        wipe_disk(disk, mark_started)
        progress("verification")
        run("udevadm", "settle", "--timeout=30")
        released = [entry for entry in discover_disks() if drive_id(entry) == job["drive"]["id"]]
        require(len(released) == 1 and released[0].identity[1:4] == disk.identity[1:4]
                and not released[0].signatures and not released[0].mounts and not released[0].reasons,
                "The drive could not be verified clear and unused.")
        job["released"] = [released[0].path]
        progress("complete")
        job["status"] = "succeeded"
    except (RuntimeError, OSError, ValueError, LookupError, subprocess.SubprocessError) as exc:
        job.update(status="partial" if job["erase_started"] else "failed", error=clean(exc, 450))
        print(job["error"], file=sys.stderr)
    finally:
        job["finished"] = stamp()
        save()
    return 0 if job["status"] == "succeeded" else 1


def require_host_mount_namespace():
    own = os.stat("/proc/self/ns/mnt")
    host = os.stat("/proc/1/ns/mnt")
    require((own.st_dev, own.st_ino) == (host.st_dev, host.st_ino),
            "The storage helper cannot see the host mount namespace.")


def deletion_ticket_path(token):
    return STATE / f"{token}.review"


def inspect_deletion(request, username):
    from decommission_inventory import inspect_array
    from pool import _uuid

    require(request.keys() == {"inspect_delete"}, "Invalid storage inspection request.")
    fsid = _uuid(request["inspect_delete"])
    require_host_mount_namespace()
    token = uuid.uuid4().hex
    with acquire(LOCK):
        require(not any(job["status"] in ACTIVE for job in map(observed_status, existing_jobs())),
                "Wait for the active storage operation to finish.")
        try:
            review = inspect_array(fsid, delete_standalone=True)
        except (StorageError, OSError, ValueError, LookupError, subprocess.SubprocessError) as exc:
            print("Storage inspection failed: " + clean(exc, 350), file=sys.stderr)
            review = {"uuid": fsid, "blockers": [clean(exc, 200)]}
        if not review["blockers"]:
            now = stamp()
            entries = list(STATE.glob("*.review"))
            for path in entries:
                if path.is_file() and now - int(path.stat().st_mtime * 1000) > DELETION_REVIEW_TTL:
                    path.unlink()
            require(sum(path.exists() for path in entries) < 64, "Too many pending storage reviews.")
            atomic(deletion_ticket_path(token), {"account": username, "uuid": fsid,
                   "review_id": review["review_id"], "boot": boot_id(), "at": now}, replace=False)
        else:
            token = None
    print(json.dumps({"ticket": token, "review": public_deletion_review(review)}, separators=(",", ":")))


def delete_action(request):
    if "delete_storage" in request:
        return "delete_storage"
    return "remove" if "remove" in request else "delete"


def validate_delete_request(request, *, background=False):
    action = delete_action(request)
    fields = {"id", action, "review", "reviewed_at"}
    allowed = fields | {"confirm"} if background else fields
    if action == "delete_storage":
        allowed |= {"ticket"}
        require(background and isinstance(request.get("ticket"), str) and ID.fullmatch(request["ticket"]),
                "A fresh administrator inspection is required.")
    require((action == "delete" or background) and request.keys() == allowed,
            "Invalid storage removal request.")
    identifier, fsid, token = request["id"], request[action], request["review"]
    require(isinstance(identifier, str) and ID.fullmatch(identifier)
            and isinstance(fsid, str) and re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", fsid)
            and isinstance(token, str) and re.fullmatch(r"[0-9a-f]{64}", token),
            "Invalid RAID deletion identity.")
    check_review_age(request["reviewed_at"], "The RAID deletion review expired. Return to Storage and review again.")
    return identifier, fsid, token


def submit_delete(request, username, *, background=False):
    from decommission_inventory import inspect_array

    identifier, fsid, token = validate_delete_request(request, background=background)
    require(not state_path(identifier).exists(), "This operation was already submitted. Read its original status.")
    action = delete_action(request)
    operation = "delete" if action == "delete_storage" else action
    verified_delete = action == "delete_storage"
    if verified_delete:
        require_host_mount_namespace()

    def inspect():
        if verified_delete:
            return inspect_array(fsid, delete_standalone=True)
        return inspect_array(fsid)

    review = None
    if not verified_delete:
        review = inspect()
        require((operation == "remove") == (review["profile"] == "single"),
                "This operation does not match the reviewed Btrfs profile.")
        require(review.get("review_id") == token and not review.get("blockers"),
                "The storage volume or its dependencies changed. Return to Storage for a fresh review.")
        if background:
            require(request["confirm"] == review["name"], "Type the exact reviewed array name to confirm deletion.")
        else:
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
        validate_delete_request(request, background=background)
        require(not state_path(identifier).exists(), "This operation was already submitted. Read its original status.")
        ticket_path = None
        if action == "delete_storage":
            ticket_path = deletion_ticket_path(request["ticket"])
            try:
                ticket = json.loads(read_root_file(ticket_path, 4096))
            except FileNotFoundError as exc:
                raise StorageError("The administrator inspection expired or was already used.") from exc
            require(ticket["account"] == username and ticket["uuid"] == fsid and ticket["review_id"] == token
                    and ticket["boot"] == boot_id() and 0 <= stamp() - ticket["at"] <= DELETION_REVIEW_TTL,
                    "The administrator inspection expired or does not match this storage.")
        for existing in map(observed_status, existing_jobs()):
            require(existing["status"] not in ACTIVE, "Wait for the active storage operation to finish.")
            prior_operation = existing.get("operation")
            prior_change_pending = prior_operation == "delete" or (
                prior_operation == "remove" and existing["status"] != "succeeded")
            require(not (prior_change_pending and existing.get("uuid") == fsid and existing.get("change_started")),
                    "An earlier operation changed this storage. Review its record before continuing.")
        reviewed = inspect()
        require(reviewed.get("review_id") == token and not reviewed.get("blockers") and
                (review is None or reviewed["profile"] == review["profile"] and reviewed["name"] == review["name"]),
                "The storage volume or its dependencies changed before admission.")
        if verified_delete:
            require(request["confirm"] == reviewed["name"], "Confirm the exact reviewed storage.")
        record = {"id": identifier, "operation": operation, "uuid": fsid, "fsid": fsid, "account": username,
                  "name": reviewed["name"], "target": reviewed["mount"], "profile": reviewed["profile"],
                  "review": reviewed, "verified_delete": action == "delete_storage", "status": "queued", "stage": "validation", "completed": [], "released": [],
                  "boot": boot_id(), "created": stamp(), "updated": stamp(), "change_started": False, "erase_started": False}
        require(len(json.dumps(record, ensure_ascii=True)) < 26_000, "The RAID review exceeds the durable job limit.")
        if ticket_path is not None:
            ticket_path.unlink()
        queue_job(record)
    announce_job(identifier, background, "Storage removal job" if operation == "remove" else "RAID deletion job")


def work_delete(job, progress, save):
    from decommission import run_job

    try:
        require(account().pw_name == job["account"], "Storage provisioning enrollment changed.")
        if job.get("verified_delete"):
            require_host_mount_namespace()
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


def submit_scrub(request, username, *, background=False):
    from maintenance import authorized_target
    fields = {"scrub", "uuid", "target", "reviewed_at"}
    require(request.keys() == (fields | {"id"} if background else fields), "Invalid scrub request.")
    action, fsid, path = request["scrub"], request["uuid"], request["target"]
    require(isinstance(action, str) and action in {"start", "cancel"} and isinstance(fsid, str)
            and isinstance(path, str), "Invalid scrub request.")
    expiry = "The maintenance review expired. Refresh storage and review again."
    check_review_age(request["reviewed_at"], expiry)
    authorized_target(fsid, path)
    if background:
        identifier = request["id"]
        require(isinstance(identifier, str) and ID.fullmatch(identifier), "Invalid scrub request ID.")
        with acquire(LOCK):
            check_review_age(request["reviewed_at"], expiry)
            authorized_target(fsid, path)
            require(not state_path(identifier).exists(), "This scrub request was already submitted. Refresh its status.")
            require(not any(job["status"] in ACTIVE for job in map(observed_status, existing_jobs())),
                    "A storage job is already active.")
            record = {"id": identifier, "operation": "scrub", "account": username, "name": "RAID scrub",
                      "target": path, "profile": "scrub", "action": action, "uuid": fsid, "status": "queued",
                      "stage": "validation", "completed": [], "boot": boot_id(), "created": stamp(), "updated": stamp()}
            queue_job(record)
        announce_job(identifier, True, "Scrub request")
        return
    phrase = "START SCRUB" if action == "start" else "CANCEL SCRUB"
    print(f"{phrase} for {path} ({fsid}).")
    if action == "start":
        print("This runs a verification scrub with Btrfs repair disabled.")
    require(input(f"Type {phrase} to confirm: ") == phrase, "Scrub request was cancelled.")
    check_review_age(request["reviewed_at"], expiry)
    authorized_target(fsid, path)
    request_scrub(action, fsid, path)
    print("Scrub request accepted. Return to Storage to check the recorded result.")


def request_scrub(action, fsid, path):
    from maintenance import scrub
    if action == "start":
        run("systemd-run", "--no-block", "--collect", f"--unit=nexora-storage-scrub-{fsid}",
            "--property=Type=exec", "--property=NoNewPrivileges=yes", "--",
            "/usr/bin/python3", "-I", "-B", str(HERE / "engine.py"), "scrub-work", fsid, path)
    else:
        scrub(fsid, path, "cancel")


def work_scrub(job, progress, save):
    from maintenance import authorized_target

    try:
        require(account().pw_name == job["account"], "Storage provisioning enrollment changed.")
        require(job["action"] in {"start", "cancel"}, "Invalid authorized scrub action.")
        authorized_target(job["uuid"], job["target"])
        progress("scrub")
        request_scrub(job["action"], job["uuid"], job["target"])
        progress("complete")
        job["status"] = "succeeded"
    except (RuntimeError, OSError, ValueError, LookupError, subprocess.SubprocessError) as exc:
        job.update(status="failed", error=clean(exc, 450))
        print(job["error"], file=sys.stderr)
    finally:
        job["finished"] = stamp()
        save()
    return 0 if job["status"] == "succeeded" else 1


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
        if job.get("operation") in ("delete", "remove"):
            return work_delete(job, progress, save)
        if job.get("operation") == "scrub":
            return work_scrub(job, progress, save)
        if job.get("operation") == "wipe":
            return work_wipe(job, progress, save)
        plan = job["plan"]
        try:
            require(account().pw_name == plan["account"], "Provisioning enrollment changed.")
            require(plan.get("snapshot", "skip") == "skip",
                    "This legacy request includes an unsupported data-drive snapshot policy. Review a new request.")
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
    if len(args) == 2 and args[0] in ("submit", "submit-background"):
        submit(args[1], background=args[0] == "submit-background")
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
