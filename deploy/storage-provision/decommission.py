"""Decommission one reviewed Btrfs filesystem without replaying signature removal."""

from contextlib import ExitStack
import array
import fcntl
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import tempfile

from common import StorageError, run
from decommission_inventory import inspect_array, verify_unmounted_members

FSTAB = Path("/etc/fstab")
BACKUP_POLICY = Path("/etc/nexora/backup-jobs.json")
BACKUP_STATE = Path("/var/lib/nexora-backup-jobs")
SNAPPER_CONFIGS = Path("/etc/snapper/configs")
SNAPPER_REGISTRY = (Path("/etc/conf.d/snapper"), Path("/etc/sysconfig/snapper"))
NAME = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_-]{0,63}")
JOB_NAME = re.compile(r"[a-z0-9][a-z0-9-]{0,31}")
DEVICE = re.compile(r"/dev/(?:sd[a-z]+|hd[a-z]+|nvme[0-9]+n[0-9]+|vd[a-z]+|xvd[a-z]+|mmcblk[0-9]+)")
# Linux BLKGETDISKSEQ on the supported Arch architectures (u64).
BLKGETDISKSEQ = 0x80081280


def require(condition, message):
    if not condition:
        raise StorageError(message)


def unescape(field):
    return re.sub(r"\\([0-7]{3})", lambda match: chr(int(match[1], 8)), field)


def remove_fstab(text, review):
    fsid = review["uuid"]
    mounts = set(review["mounts"])
    paths = {member["path"] for member in review["members"]}
    names = {review.get("name"), review.get("label")}
    rows = []
    for row in text.splitlines(keepends=True):
        fields = [unescape(value) for value in row.split("#", 1)[0].split()]
        if len(fields) < 2:
            rows.append(row)
            continue
        source, target = fields[:2]
        target = os.path.normpath(target)
        uuid_source = source.casefold() in {f"uuid={fsid}", f"/dev/disk/by-uuid/{fsid}"}
        member_source = source.startswith("/dev/") and os.path.realpath(source) in paths
        label_source = any(name and source in {f"LABEL={name}", f"/dev/disk/by-label/{name}"} for name in names)
        if uuid_source:
            require(target in mounts and len(fields) >= 3 and fields[2] == "btrfs",
                    "A matching fstab source has an unreviewed mount or filesystem type.")
            continue
        require(target not in mounts and not member_source and not label_source,
                "An ambiguous fstab entry requires a UUID-based mount and administrator review.")
        rows.append(row)
    return "".join(rows)


def read_config(path, limit, *, private=False):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    with os.fdopen(fd, "rb") as stream:
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_nlink == 1
                and not info.st_mode & (0o077 if private else 0o022), "Unsafe configuration ownership or type.")
        data = stream.read(limit + 1)
    require(len(data) <= limit, "Configuration exceeds the verification limit.")
    return data, info


def fsync_directory(directory):
    fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def persist_copy(path, data):
    with path.open("xb") as stream:
        stream.write(data)
        stream.flush()
        os.fsync(stream.fileno())
    fsync_directory(path.parent)


def replace_config(path, before, revised, *, kind="", limit=1 << 20):
    current, metadata = read_config(path, limit)
    require(current == before, f"{path.name} changed after review.")
    with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".nexora-decommission-", delete=False) as file:
        candidate = Path(file.name)
        try:
            file.write(revised)
            file.flush()
            os.fchown(file.fileno(), metadata.st_uid, metadata.st_gid)
            os.fchmod(file.fileno(), stat.S_IMODE(metadata.st_mode))
            os.fsync(file.fileno())
            if kind == "fstab":
                run("findmnt", "--verify", "--tab-file", str(candidate))
            reread, check = read_config(path, limit)
            require(reread == before and (check.st_dev, check.st_ino, check.st_mtime_ns) ==
                    (metadata.st_dev, metadata.st_ino, metadata.st_mtime_ns), f"{path.name} changed after review.")
            os.replace(candidate, path)
            fsync_directory(path.parent)
        finally:
            candidate.unlink(missing_ok=True)


def prepare_fstab(review, artifacts):
    original, _ = read_config(FSTAB, 1 << 20)
    revised = remove_fstab(original.decode(errors="surrogateescape"), review).encode(errors="surrogateescape")
    persist_copy(artifacts / "fstab.before", original)
    return original, revised


def same_authorization(before, current, *, allow_schedule_changes=False):
    fields = ("uuid", "name", "profile", "mount", "mounts", "mount_records", "members",
              "fstab_digest", "fstab_mounts", "subvolumes", "snapshots", "snapshot_configs", "backup_jobs")
    return (not current.get("blockers") and all(before.get(key) == current.get(key) for key in fields)
            and (allow_schedule_changes or before["review_id"] == current["review_id"]))


def unit_idle(unit):
    state = run("systemctl", "show", "--property=ActiveState", "--value", unit).strip()
    require(state in {"inactive", "failed"}, f"A related backup operation is active: {unit}.")


def check_snapshot_inputs(review):
    jobs = review.get("backup_jobs", [])
    names = review.get("snapshot_configs", [])
    require(all(isinstance(name, str) and NAME.fullmatch(name) for name in names),
            "Snapper configuration identities could not be verified.")
    for job in jobs:
        require(JOB_NAME.fullmatch(job.get("id", "")) and job.get("kind") == "snapshot"
                and job.get("source") in review["mounts"] and job.get("destination") == job["source"]
                and job.get("source_identity", {}).get("uuid") == review["uuid"]
                and job.get("destination_identity") == job.get("source_identity"),
                "Resolve independent backup dependencies before deleting this array.")
    for name in names:
        raw, _ = read_config(SNAPPER_CONFIGS / name, 65536)
        subvolumes = re.findall(rb'^SUBVOLUME="([^"\r\n]+)"$', raw, re.M)
        require(len(subvolumes) == 1 and os.fsdecode(subvolumes[0]) in review["mounts"],
                "Snapper configuration no longer belongs to the selected mounts.")


def retire_schedules(review):
    check_snapshot_inputs(review)
    for job in review.get("backup_jobs", []):
        identifier = job["id"]
        for mode in ("job", "manual", "verify"):
            unit_idle(f"nexora-backup-{mode}@{identifier}.service")
        if job.get("calendar"):
            timer = f"nexora-backup-job-{identifier}.timer"
            run("systemctl", "disable", "--now", timer)
            unit_idle(timer)
            unit_idle(f"nexora-backup-job@{identifier}.service")
    for name in review.get("snapshot_configs", []):
        run("snapper", "-c", name, "set-config", "TIMELINE_CREATE=no", "TIMELINE_CLEANUP=no",
            "NUMBER_CLEANUP=no", "EMPTY_PRE_POST_CLEANUP=no")


def retire_snapper(review, artifacts):
    check_snapshot_inputs(review)
    jobs = review.get("backup_jobs", [])
    names = set(review.get("snapshot_configs", []))
    if jobs:
        raw, _ = read_config(BACKUP_POLICY, 128 << 10, private=True)
        policy = json.loads(raw)
        records = policy.get("jobs")
        require(policy.get("version") == 1 and isinstance(records, list),
                "The backup policy cannot be safely updated.")
        ids = {job["id"] for job in jobs}
        require([row for row in records if row.get("id") in ids] == jobs,
                "The local snapshot policy changed. Verify the array before proceeding.")
        persist_copy(artifacts / "backup-jobs.before.json", raw)
        policy["jobs"] = [row for row in records if row.get("id") not in ids]
        revised = (json.dumps(policy, ensure_ascii=True, indent=2) + "\n").encode()
        replace_config(BACKUP_POLICY, raw, revised, limit=128 << 10)
    if not names:
        return
    for registry in SNAPPER_REGISTRY:
        try:
            raw, _ = read_config(registry, 65536)
        except FileNotFoundError:
            continue
        source = raw.decode()
        matches = list(re.finditer(r'^SNAPPER_CONFIGS="([a-zA-Z0-9_ -]*)"[ \t]*(?:#[^\n]*)?$', source, re.M))
        require(len(matches) <= 1 and len(matches) == len(re.findall(r"^\s*SNAPPER_CONFIGS\s*=", source, re.M)),
                "Snapper registration syntax requires administrator review.")
        if matches:
            entry = matches[0]
            retained = " ".join(name for name in entry[1].split() if name not in names)
            if retained != entry[1]:
                persist_copy(artifacts / ("snapper-" + registry.parent.name + ".before"), raw)
                revised = source[:entry.start(1)] + retained + source[entry.end(1):]
                replace_config(registry, raw, revised.encode(), limit=65536)
    for name in sorted(names):
        path = SNAPPER_CONFIGS / name
        raw, before = read_config(path, 65536)
        persist_copy(artifacts / f"snapper-{name}.retired", raw)
        current, after = read_config(path, 65536)
        require(current == raw and (before.st_dev, before.st_ino) == (after.st_dev, after.st_ino),
                "Snapper configuration changed during retirement.")
        path.unlink()
        fsync_directory(path.parent)


def current_mount_id(target):
    output = run("findmnt", "--mountpoint", target, "--noheadings", "--output", "ID")
    value = output.strip()
    require(value.isdecimal(), f"Unable to revalidate mount {target}.")
    return value


def refuse_changed_mounts(review):
    for record in review["mount_records"]:
        require(current_mount_id(record["target"]) == str(record["id"]),
                f"The mount identity changed for {record['target']}.")


def pinned_identity(fd, member):
    node = os.fstat(fd)
    require(stat.S_ISBLK(node.st_mode) and f"{os.major(node.st_rdev)}:{os.minor(node.st_rdev)}" == member["dev_t"],
            "A reviewed drive path no longer resolves to the same block device.")
    sequence = array.array("Q", [0])
    fcntl.ioctl(fd, BLKGETDISKSEQ, sequence, True)
    require(str(sequence[0]) == str(member["diskseq"]), "A reviewed drive was disconnected or replaced.")


def descriptor_command(fd, *args):
    process = subprocess.run(args, stdin=subprocess.DEVNULL, capture_output=True, text=True, errors="replace",
                             pass_fds=(fd,), timeout=30, env={"PATH": "/usr/bin", "LC_ALL": "C"})
    require(process.returncode == 0 and len(process.stdout) <= 65536,
            f"{args[0]} did not verify the authorized member (exit {process.returncode}).")
    return process.stdout


def signature_rows(fd, path):
    output = descriptor_command(fd, "wipefs", "--json", "--output", "TYPE,UUID", "--", path)
    rows = json.loads(output).get("signatures")
    require(isinstance(rows, list) and all(isinstance(row, dict) for row in rows),
            "The member signature inventory is unavailable.")
    return rows


def remove_member_signature(member, uuid):
    require(DEVICE.fullmatch(member["path"]), "Invalid reviewed device path.")
    fd = os.open(member["path"], os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        pinned_identity(fd, member)
        path = f"/proc/self/fd/{fd}"
        signatures = signature_rows(fd, path)
        require(signatures and all(row.get("type") == "btrfs" and row.get("uuid") == uuid for row in signatures),
                "The member has missing or unrelated signatures.")
        pinned_identity(fd, member)
        descriptor_command(fd, "wipefs", "--all", "--types", "btrfs", "--lock=nonblock", "--", path)
        pinned_identity(fd, member)
        require(not signature_rows(fd, path), "A signature is still present on the reviewed member.")
    finally:
        os.close(fd)


def final_verification(review, *, preserve_signatures=False):
    verify_unmounted_members(review, remaining=review["members"] if preserve_signatures else [])
    current, _ = read_config(FSTAB, 1 << 20)
    text = current.decode(errors="surrogateescape")
    require(remove_fstab(text, review) == text, "A persistent entry for the storage mount remains.")
    if preserve_signatures:
        return
    for member in review["members"]:
        fd = os.open(member["path"], os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
        try:
            pinned_identity(fd, member)
            require(not signature_rows(fd, f"/proc/self/fd/{fd}"), f"{member['path']} still reports a signature.")
        finally:
            os.close(fd)


def run_job(job, progress, save):
    from engine import STATE, acquire, safe_directory

    review = job["review"]
    standalone = job.get("operation") == "remove"
    verified_delete = job.get("verified_delete") is True and job.get("operation") == "delete"
    require(verified_delete or standalone == (review["profile"] == "single"),
            "The operation does not match the reviewed Btrfs profile.")
    require(not job.get("released") and not job.get("change_started") and not job.get("erase_started"),
            "A deletion must never resume after changes have started.")
    def inspect():
        if verified_delete:
            return inspect_array(review["uuid"], delete_standalone=True)
        return inspect_array(review["uuid"])

    artifacts = STATE / f"{job['id']}.decommission"
    safe_directory(artifacts, 0o700)
    with ExitStack() as locks:
        if BACKUP_STATE.is_dir():
            locks.enter_context(acquire(BACKUP_STATE / "operation.lock"))
        if BACKUP_POLICY.exists():
            locks.enter_context(acquire(BACKUP_POLICY.with_name(".nexora-provision-snapshots.lock")))
        current = inspect()
        require(same_authorization(review, current), "The RAID review or its dependencies changed. Review it again.")

        progress("fstab_backup")
        before, revised = prepare_fstab(review, artifacts)
        if not standalone:
            progress("schedules")
            job["change_started"] = True
            save()
            retire_schedules(review)
        current = inspect()
        require(same_authorization(review, current, allow_schedule_changes=not standalone),
                "Storage identity or dependencies changed before unmount.")
        refuse_changed_mounts(review)
        if standalone:
            job["change_started"] = True
        progress("unmount")
        for record in sorted(review["mount_records"], key=lambda mount: mount["target"].count("/"), reverse=True):
            require(current_mount_id(record["target"]) == str(record["id"]), "A reviewed mount changed before unmount.")
            try:
                run("umount", "--", record["target"])
            except StorageError:
                if standalone and not job.get("unmounted"):
                    try:
                        if current_mount_id(record["target"]) == str(record["id"]):
                            job["change_started"] = False
                    except (StorageError, OSError):
                        pass  # The mount outcome is uncertain. Keep the recovery checkpoint.
                raise
            job.setdefault("unmounted", []).append(record["target"])
            save()

        verify_unmounted_members(review)
        progress("fstab")
        if before != revised:
            replace_config(FSTAB, before, revised, kind="fstab")
        run("systemctl", "daemon-reload")
        if standalone:
            progress("verification")
            final_verification(review, preserve_signatures=True)
            job["released"] = [member["path"] for member in review["members"]]
            progress("complete")
            return
        progress("snapper")
        retire_snapper(review, artifacts)

        progress("signatures")
        job["released"] = []
        for index, member in enumerate(review["members"]):
            verify_unmounted_members(review, remaining=review["members"][index:])
            job["erase_started"] = True
            job["erasing_member"] = member["path"]
            save()
            remove_member_signature(member, review["uuid"])
            job["released"].append(member["path"])
            job.pop("erasing_member", None)
            save()

        progress("refresh")
        for member in review["members"]:
            run("btrfs", "device", "scan", "--forget", "--", member["path"])
            run("udevadm", "trigger", "--action=change", "--subsystem-match=block",
                f"--sysname-match={Path(member['path']).name}")
        run("udevadm", "settle", "--timeout=30")
        progress("verification")
        final_verification(review)
        progress("complete")
