"""Identify approved roots and guard all Immich bind mounts before each use."""
from contextlib import contextmanager, ExitStack
import hashlib
import json
import os
from pathlib import Path
import re
import stat

from app_common import read_file, require, run

FILESYSTEMS = {"btrfs", "ext4", "xfs"}
SAFE_PATH = re.compile(r"/[A-Za-z0-9_./+ -]{1,768}")
UUID = re.compile(r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")


def digest(*parts):
    return hashlib.sha256(json.dumps(parts).encode()).hexdigest()


def disk_info():
    """Collect all physical ancestors, including multiple members of one Btrfs UUID."""
    devices = json.loads(run("lsblk", "--json", "--tree", "--output", "NAME,TYPE,UUID,ROTA"))
    by_uuid = {}

    def visit(node, disk=None):
        if node["type"] == "disk":
            disk = node
        if disk and node.get("uuid"):
            by_uuid.setdefault(node["uuid"].lower(), {})[disk["name"]] = disk.get("rota")
        for child in node.get("children", []):
            visit(child, disk)
    for device in devices["blockdevices"]:
        visit(device)
    return by_uuid


def mounted_id(fd):
    # Unlike st_dev this distinguishes nested bind mounts and Btrfs subvolume mounts.
    info = Path(f"/proc/self/fdinfo/{fd}").read_text()
    return int(re.search(r"^mnt_id:\s+(\d+)$", info, re.M)[1])


def btrfs_level(uuid, sysfs=Path("/sys/fs/btrfs")):
    # Match the existing storage monitor. Mixed profiles must not imply redundancy.
    profiles = {"single", "dup", "raid0", "raid1", "raid10", "raid1c3", "raid1c4", "raid5", "raid6"}
    def levels(category):
        folder = sysfs / uuid / "allocation" / category
        return {p.name for p in folder.iterdir() if p.name in profiles and p.is_dir()}
    try:
        data = levels("data")
        if len(data) == 1 and data == levels("metadata"):
            level = data.pop()
            if level.startswith("raid"):
                return "Btrfs RAID " + level[4:].upper()
    except OSError:
        pass
    return ""


def candidate(path, row, disks):
    uuid = (row.get("uuid") or "").lower()
    fs = row["fstype"]
    options = row["options"].split(",")
    subvol = next((o for o in options if o.startswith("subvolid=")), "")
    if (fs not in FILESYSTEMS or not UUID.fullmatch(uuid) or "rw" not in options
            or "degraded" in options or "ro" in options or not row["fsroot"] or (fs == "btrfs" and not subvol)
            or not SAFE_PATH.fullmatch(str(path)) or path.resolve(strict=True) != path
            or not os.access(path, os.X_OK)):
        return None
    fd = os.open(path, os.O_PATH | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        if mounted_id(fd) != int(row["id"]):
            return None
        space = os.fstatvfs(fd)
        identity = digest(str(path), row["target"], fs, uuid, row["fsroot"], subvol)
    finally:
        os.close(fd)
    members = disks.get(uuid, {})
    label = row.get("label") or ""
    name = label if label and label.isprintable() and len(label) <= 100 else str(path)
    return dict(id=identity, path=str(path), name=name, filesystem=fs, database=True,
                raid=btrfs_level(uuid) if fs == "btrfs" else "",
                availableBytes=space.f_bavail * space.f_frsize,
                deviceGroup=digest(sorted(members)) if members else digest(uuid),
                _mount=int(row["id"]), _uuid=uuid, _members=set(members),
                _ssd=bool(members) and all(v in (False, 0) for v in members.values()))


def inventory(home, extra):
    data = json.loads(run("findmnt", "--json", "--list", "--output",
                          "ID,TARGET,FSTYPE,UUID,FSROOT,OPTIONS,LABEL"))
    disks = disk_info()
    rows = data["filesystems"]
    candidates = []
    for row in rows:
        target = Path(row["target"])
        paths = []
        if home == target or target in home.parents:
            paths.append(home)
        if target != home and (str(target) in extra or
                               any(parent in target.parents for parent in
                                   (Path("/Storage"), Path("/mnt"), Path("/media")))):
            paths.append(target)
        for path in paths:
            try:
                root = candidate(path, row, disks)
            except OSError:
                continue
            if root:
                candidates.append(root)
    return sorted(candidates, key=lambda c: (c["path"] != str(home), c["path"]))[:64]


def selected(config, roots):
    result = {}
    for role in ("database", "media", "backup"):
        if role == "backup" and not config["backupEnabled"]:
            continue
        root = next((r for r in roots if r["id"] == config[role]), None)
        require(root is not None, f"The selected {role} mount is missing or its identity changed.")
        start = Path(root["path"])
        text = config.get(role + "Path") or str(start)
        path = Path(text)
        require(SAFE_PATH.fullmatch(text) and text == str(path)
                and path.is_relative_to(start)
                and all(not d.startswith(".") and d != "nexora-immich" for d in path.relative_to(start).parts),
                f"Choose an existing, non-hidden {role} folder inside the selected mount.")
        result[role] = (path, root)
    return result


@contextmanager
def directory(path, mount, *, parent=None, create=False):
    # Pin each directory while preparing data and invoking Compose. Never create a
    # parent folder on a vanished mount or follow a replacement symlink.
    if create:
        os.mkdir(path, mode=0o700, dir_fd=parent)
    fd = os.open(path, os.O_DIRECTORY | os.O_NOFOLLOW | os.O_PATH, dir_fd=parent)
    try:
        require(mounted_id(fd) == mount, "Storage mount changed. Restore it before continuing.")
        yield fd
    finally:
        os.close(fd)


@contextmanager
def locations(config, roots, job_id=None, *, create=False):
    """Preflight without writes, or create/verify exclusively claimed private data directories."""
    paths = {}
    with ExitStack() as stack:
        for role, (base, root) in selected(config, roots).items():
            mount = root["_mount"]
            cursor = Path(root["path"])
            fd = stack.enter_context(directory(cursor, mount))
            for part in base.relative_to(cursor).parts:
                fd = stack.enter_context(directory(part, mount, parent=fd))
                cursor /= part
            info = os.fstat(fd)
            require(info.st_uid in {0, os.getuid()} and not info.st_mode & 0o002
                    and os.access(base, os.W_OK | os.X_OK) and base.resolve(strict=True) == base,
                    f"Choose a safe writable folder for {role}.")
            parent = base / "nexora-immich"
            paths[role] = parent / role
            if not job_id:
                require(not os.path.lexists(parent),
                        "An Immich data directory already exists. Select an unused location.")
                continue
            fresh = create and not os.path.lexists(parent)
            claim = stack.enter_context(directory(parent.name, mount, parent=fd, create=fresh))
            current = os.fstat(claim)
            require(current.st_uid == os.getuid() and not current.st_mode & 0o077,
                    "Unsafe Immich storage permissions.")
            marker = Path(f"/proc/self/fd/{claim}/.nexora-installation")
            if fresh:
                with marker.open("x") as file:
                    os.fchmod(file.fileno(), 0o600)
                    json.dump({"jobId": job_id, "mount": root["id"]}, file)
                    file.flush()
                    os.fsync(file.fileno())
            require(json.loads(read_file(marker)) == {"jobId": job_id, "mount": root["id"]},
                    "Existing data belongs to another installation.")
            child = stack.enter_context(directory(role, mount, parent=claim,
                                                  create=create and not os.path.lexists(paths[role])))
            require(os.path.samestat(os.fstat(child), paths[role].lstat()),
                    "Storage changed during setup. Check the mounted folder.")
        yield paths
