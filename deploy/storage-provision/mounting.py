"""Publish a newly formatted, verified Btrfs filesystem at an approved target."""

import json
import os
from pathlib import Path
import re
import stat
import tempfile

from common import StorageError, run
import pool


STORAGE = Path("/Storage")
COMPONENT = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
ACCOUNT = re.compile(r"[a-z_][a-z0-9_-]{0,31}")
PROFILES = {
    "single": ("single", "dup"),
    "raid0": ("raid0", "raid0"),
    "raid1": ("raid1", "raid1"),
    "raid10": ("raid10", "raid10"),
}
PROBE = """import os, sys, tempfile
fd = os.open(sys.argv[1], os.O_DIRECTORY | os.O_NOFOLLOW | os.O_RDONLY)
info = os.fstat(fd)
if (info.st_dev, info.st_ino) != (int(sys.argv[2]), int(sys.argv[3])):
    raise RuntimeError("Storage directory changed")
os.fchdir(fd)
with tempfile.TemporaryDirectory(prefix=".nexora-access-", dir=".") as folder:
    source = os.path.join(folder, "created")
    renamed = os.path.join(folder, "renamed")
    subfolder = os.path.join(folder, "folder")
    os.mkdir(subfolder)
    moved = os.path.join(subfolder, "moved")
    with open(source, "xb") as stream:
        stream.write(b"Nexora storage access check")
    os.rename(source, renamed)
    os.rename(renamed, moved)
    os.unlink(moved)
    os.rmdir(subfolder)
"""


def _local_account(name):
    pool._check(isinstance(name, str) and ACCOUNT.fullmatch(name) and name != "nexora", "Invalid access account.")
    record = run("getent", "-s", "files", "passwd", name).strip().split(":")
    pool._check(len(record) == 7 and record[0] == name and record[2].isdecimal() and record[3].isdecimal(),
                "Access requires an existing local account.")
    uid, gid = int(record[2]), int(record[3])
    pool._check(1000 <= uid < 65534 and gid != 0, "Access requires an ordinary local account.")
    return uid, gid


def _fstab_entries(data):
    for line in data.decode(errors="surrogateescape").splitlines():
        fields = line.split("#", 1)[0].split()
        if len(fields) < 2:
            continue
        source, mount = (re.sub(r"\\([0-7]{3})", lambda match: chr(int(match[1], 8)), val.strip("\"'"))
                         for val in fields[:2])
        yield source, os.path.normpath(mount)


def _fstab_conflict(data, target, label, fsid=None, paths=()):
    target = str(target).casefold()
    for source, mount in _fstab_entries(data):
        if (mount.casefold() == target or mount.casefold().startswith(target + "/")
                or source.casefold() in {f"label={label.casefold()}", f"/dev/disk/by-label/{label.casefold()}"}
                or fsid and source.lower() in {f"uuid={fsid}", f"/dev/disk/by-uuid/{fsid}"}
                or source.startswith("/dev/") and os.path.realpath(source) in paths):
            raise StorageError("A conflicting storage entry is already present in fstab.")


NAME_CONFLICTS = {
    "mount": "Storage is already mounted at this location.",
    "fstab": "An existing startup mount uses this name or location.",
    "label": "An existing filesystem uses this label.",
    "directory": "The mount location already contains a directory or file.",
    "unsafe_directory": "The former mount directory must be empty and safe to reuse.",
}


def name_conflicts(reusable_targets=(), *, target=None, labels=()):
    """Collect current conflicts, verifying recorded mount directories before reuse."""
    conflicts = {}

    def record(name, reason):
        if COMPONENT.fullmatch(name):
            conflicts.setdefault(name.casefold(), reason)

    def mount_name(path, reason):
        if isinstance(path, str) and STORAGE in Path(path).parents:
            record(Path(path).relative_to(STORAGE).parts[0], reason)

    for row in pool._mounts():
        mount_name(row.get("target"), "mount")
    fstab, _ = pool._read_fstab()
    for source, mount in _fstab_entries(fstab):
        mount_name(mount, "fstab")
        for prefix in ("LABEL=", "/dev/disk/by-label/"):
            if source.casefold().startswith(prefix.casefold()):
                record(source[len(prefix):], "fstab")
    for label in [*labels, *(row.get("label") for row in pool._inventory())]:
        if isinstance(label, str):
            record(label, "label")
    if pool._directory(STORAGE):
        with os.scandir(STORAGE) as entries:
            for index, entry in enumerate(entries):
                pool._check(index < 4096, "Too many names to verify under /Storage.")
                if entry.path in reusable_targets and (target is None or entry.path == str(target)):
                    try:
                        _validate_empty_target(Path(entry.path))
                        continue
                    except (StorageError, OSError):
                        record(entry.name, "unsafe_directory")
                else:
                    record(entry.name, "directory")
    return conflicts


def check_target(plan, reusable_targets=(), *, labels=()):
    target = Path(plan["target"])
    pool._check(target.parent == STORAGE and str(target) == plan["target"] and COMPONENT.fullmatch(target.name),
                "Choose an immediate child of /Storage for the mount.")
    pool._check(COMPONENT.fullmatch(plan["label"]) and COMPONENT.fullmatch(plan["subvolume"]),
                "Use a simple filesystem label and subvolume name.")
    _local_account(plan["account"])
    conflicts = name_conflicts(reusable_targets, target=target, labels=labels)
    for name in (target.name, plan["label"]):
        reason = conflicts.get(name.casefold())
        if reason:
            raise StorageError(NAME_CONFLICTS[reason])
    _fstab_conflict(pool._read_fstab()[0], target, plan["label"])
    run("findmnt", "--verify", "--tab-file", str(pool.FSTAB))


def _member_set(label, fsid):
    records = [row for row in pool._inventory()
               if row.get("label") == label or (row.get("uuid") or "").lower() == fsid]
    pool._check(records and all(row.get("fstype") == "btrfs" and row.get("label") == label
                               and (row.get("uuid") or "").lower() == fsid
                               and str(row.get("path")).startswith("/dev/") for row in records),
                "Btrfs inventory differs from the authorized label and UUID.")
    return {os.path.realpath(row["path"]) for row in records}


def _verify_pool(target, plan, fsid, paths):
    info = run("btrfs", "filesystem", "show", "--raw", str(target))
    header = re.search(r"^Label:\s*'([^']*)'\s+uuid:\s*(\S+)\s*$", info, re.M)
    count = re.search(r"Total devices\s+(\d+)", info)
    members = re.findall(r"^\s*devid\s+\d+\s+size\s+\d+\s+used\s+\d+\s+path\s+(.+?)\s*$", info, re.M)
    pool._check(header and header[1] == plan["label"] and header[2].lower() == fsid and count
                and int(count[1]) == len(members) == len(paths)
                and {os.path.realpath(member) for member in members} == paths,
                "Btrfs label, UUID or member verification failed.")
    usage = run("btrfs", "filesystem", "usage", "--raw", str(target))
    missing = re.search(r"Device missing:\s*(\d+)\s*$", usage, re.M)
    profiles = {(kind.lower(), level.strip().lower()) for kind, level in
                re.findall(r"^\s*(Data|Metadata),\s*([^:]+):", usage, re.M | re.I)}
    data, metadata = PROFILES[plan["profile"]]
    pool._check(missing and int(missing[1]) == 0 and profiles == {("data", data), ("metadata", metadata)},
                "Unexpected Btrfs allocation profiles or missing members.")


def _verify_subvolume(target, name):
    output = run("btrfs", "subvolume", "show", str(target))
    found = re.search(r"^\s*Name:\s*(\S+)\s*$", output, re.M)
    parent = re.search(r"^\s*Top level ID:\s*(\d+)\s*$", output, re.M)
    pool._check(found and found[1] == name and parent and parent[1] == "5",
                "The expected top-level storage subvolume was not observed.")


def _fd_mount_id(descriptor):
    for line in Path(f"/proc/self/fdinfo/{descriptor}").read_text().splitlines():
        if line.startswith("mnt_id:"):
            return int(line.split(":", 1)[1])
    raise StorageError("The target mount identity is unavailable.")


def _validate_empty_target(target, *, protect=False):
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    parent = os.open(STORAGE, flags)
    try:
        parent_info = os.fstat(parent)
        pool._check(parent_info.st_uid == os.geteuid() and not parent_info.st_mode & 0o022,
                    "The storage root is unsafe.")
        descriptor = os.open(target.name, flags, dir_fd=parent)
        try:
            info = os.fstat(descriptor)
            pool._check(stat.S_ISDIR(info.st_mode) and info.st_uid == os.geteuid() and not info.st_mode & 0o022
                        and _fd_mount_id(parent) == _fd_mount_id(descriptor) and not os.listdir(descriptor),
                        "The mount directory is unsafe or contains data.")
            # If mounting later fails, users and apps cannot write to the parent filesystem.
            if protect:
                os.fchmod(descriptor, 0)
        finally:
            os.close(descriptor)
    finally:
        os.close(parent)


def _ensure_empty_target(target, *, reuse=False):
    STORAGE.mkdir(mode=0o755, exist_ok=True)
    pool._directory(STORAGE)
    target.mkdir(mode=0o000, exist_ok=reuse)
    _validate_empty_target(target, protect=True)


def _discover_owner():
    try:
        fd = os.open("/etc/nexora-apps.json", os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return None
    with os.fdopen(fd, "r", encoding="utf-8") as handle:
        info = os.fstat(handle.fileno())
        pool._check(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and not info.st_mode & 0o022
                    and info.st_size <= 65536, "Review the Discover enrollment before preparing new storage.")
        content = json.loads(handle.read(65537))
    owner = content.get("owner") if isinstance(content, dict) else None
    if owner is not None:
        _local_account(owner)
    return owner


def _configure_access(target, fsid, root, mount_id, account):
    discover_owner = _discover_owner()
    entries = [("data", account)]
    if discover_owner is not None and discover_owner != account:
        entries.append(("app-data", discover_owner))
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    descriptor = os.open(target, flags)
    try:
        info = os.fstat(descriptor)
        pool._check(pool._mounted(target, fsid, root) == mount_id
                    and _fd_mount_id(descriptor) == int(mount_id) and info.st_uid == 0
                    and not info.st_mode & 0o022, "Storage mount switched before access setup.")
        os.fchmod(descriptor, 0o755)
        for folder, owner in entries:
            uid, gid = _local_account(owner)
            os.mkdir(folder, 0o700, dir_fd=descriptor)
            directory = os.open(folder, flags, dir_fd=descriptor)
            try:
                pool._check(_fd_mount_id(directory) == int(mount_id), "Storage data directory changed.")
                os.fchown(directory, uid, gid)
                identity = os.fstat(directory)
            finally:
                os.close(directory)
            run("runuser", "-u", owner, "--", "/usr/bin/python3", "-I", "-B", "-c", PROBE,
                str(target / folder), str(identity.st_dev), str(identity.st_ino))
        pool._check(pool._mounted(target, fsid, root) == mount_id, "Storage mount switched during access verification.")
    finally:
        os.close(descriptor)


def complete_mount(plan, fsid, paths, progress, *, reuse_target=False):
    fsid = pool._uuid(fsid)
    target = Path(plan["target"])
    subvolume = plan["subvolume"]
    root = "/" + subvolume
    expected = {os.path.realpath(path) for path in paths}
    profile = plan["profile"]
    count = len(paths)
    valid_count = {"single": count == 1, "raid0": count >= 1, "raid1": count >= 2, "raid10": count >= 3}
    valid_members = len(expected) == count and valid_count.get(profile, False)
    pool._check(valid_members and _member_set(plan["label"], fsid) == expected, "Unexpected Btrfs members.")
    pool._check(not any((row.get("uuid") or "").lower() == fsid or row.get("target") == str(target)
                        or str(row.get("target")).startswith(str(target) + "/") for row in pool._mounts()),
                "The filesystem or target is already mounted.")
    original, metadata = pool._read_fstab()
    _fstab_conflict(original, target, plan["label"], fsid, expected)

    progress("subvolume")
    directory = Path(tempfile.mkdtemp(prefix="nexora-subvol-", dir=pool.RUNTIME))
    top = directory / "top"
    top.mkdir(mode=0o700)
    try:
        with pool._new_mount(top, fsid, "/", "-t", "btrfs", "-o", "rw,subvolid=5", f"UUID={fsid}") as mount_id:
            _verify_pool(top, plan, fsid, expected)
            pool._check(not os.path.lexists(top / subvolume), "The requested subvolume already exists.")
            run("btrfs", "subvolume", "create", str(top / subvolume))
            _verify_subvolume(top / subvolume, subvolume)
            pool._check(pool._mounted(top, fsid, "/") == mount_id, "Temporary mount changed.")
            run("umount", str(top))
    finally:
        if not os.path.ismount(top):
            top.rmdir()
            directory.rmdir()

    progress("fstab")
    _ensure_empty_target(target, reuse=reuse_target)
    options = f"rw,compress=zstd:3,noatime,nosuid,nodev,subvol={subvolume}"
    entry = f"UUID={fsid} {target} btrfs {options} 0 0\n".encode()
    updated = original + (b"\n" if original and not original.endswith(b"\n") else b"") + entry
    backup = pool._stage(original, metadata, "fstab.nexora-backup-")
    candidate = pool._stage(updated, metadata, ".fstab.nexora-")
    try:
        run("findmnt", "--verify", "--tab-file", str(candidate))
        latest, latest_metadata = pool._read_fstab()
        pool._check(latest == original and os.path.samestat(latest_metadata, metadata)
                    and latest_metadata.st_ctime_ns == metadata.st_ctime_ns, "fstab changed before publication.")
        pool._replace(candidate)
        run("systemctl", "daemon-reload")
        progress("mount")
        with pool._new_mount(target, fsid, root) as mount_id:
            progress("permissions")
            _configure_access(target, fsid, root, mount_id, plan["account"])
            progress("verify")
            _verify_pool(target, plan, fsid, expected)
            _verify_subvolume(target, subvolume)
            space = os.statvfs(target)
            total = space.f_blocks * space.f_frsize
            available = space.f_bavail * space.f_frsize
            pool._check(0 <= available <= total and total > 0, "Invalid filesystem capacity.")
            pool._check(pool._mounted(target, fsid, root) == mount_id and pool._read_fstab()[0] == updated,
                        "Mount or fstab changed during verification.")
            return {"total": total, "available": available, "data_path": str(target / "data")}
    except BaseException:
        if not candidate.exists():
            pool._check(pool._read_fstab()[0] == updated, f"fstab changed. Review {backup} manually.")
            pool._replace(pool._stage(original, metadata, ".fstab.nexora-rollback-"))
            run("systemctl", "daemon-reload")
        raise
    finally:
        candidate.unlink(missing_ok=True)
