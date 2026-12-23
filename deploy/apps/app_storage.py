"""Identify approved roots and guard all Immich bind mounts before each use."""
from contextlib import contextmanager, ExitStack
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import sys

from app_common import Blocked, read_file, require, run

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
    ssd = bool(members) and all(v in (False, 0) for v in members.values())
    return dict(id=identity, path=str(path), name=name, filesystem=fs, database=True,
                raid=btrfs_level(uuid) if fs == "btrfs" else "",
                availableBytes=space.f_bavail * space.f_frsize,
                deviceGroup=digest(sorted(members)) if members else digest(uuid),
                _mount=int(row["id"]), _uuid=uuid, _members=set(members),
                _ssd=ssd, ssd=ssd)


def writable_base(path, mount, *, owner=None):
    with directory(path, mount) as descriptor:
        info = os.fstat(descriptor)
        expected = {0, os.getuid()} if owner is None else {owner}
        require(info.st_uid in expected and not info.st_mode & 0o002
                and os.access(path, os.W_OK | os.X_OK)
                and path.resolve(strict=True) == path,
                "The selected drive does not provide a safe writable application directory.")


def install_base(path, mount):
    """Prefer the selected mount; use its managed data child when required."""
    try:
        writable_base(path, mount)
        return path
    except Blocked:
        pass
    with directory(path, mount) as root:
        info = os.fstat(root)
        require(info.st_uid == 0 and not info.st_mode & 0o022,
                "The selected drive does not provide a safe writable application directory.")
        for name in ("data", "app-data"):
            child = path / name
            try:
                entry = os.stat(child.name, dir_fd=root, follow_symlinks=False)
            except FileNotFoundError:
                continue
            if not stat.S_ISDIR(entry.st_mode):
                continue
            with directory(child.name, mount, parent=root) as descriptor:
                try:
                    writable_base(child, mount, owner=os.getuid())
                except (OSError, Blocked):
                    continue
                require(os.path.samestat(os.fstat(descriptor), child.lstat()),
                        "The managed storage directory changed.")
                return child
    raise Blocked("The selected drive does not provide a safe writable application directory.")


def needs_storage_access(path, mount):
    """Allow sudo to create app-data only on a protected, actually mounted root."""
    try:
        with directory(path, mount) as root:
            info = os.fstat(root)
            if info.st_uid != 0 or info.st_mode & 0o022 or not os.access(path, os.X_OK):
                return False
            # lstat distinguishes an occupied path (including a broken symlink)
            # from a missing path. Never propose replacing an existing child.
            try:
                os.stat("app-data", dir_fd=root, follow_symlinks=False)
            except FileNotFoundError:
                return True
    except (OSError, Blocked):
        pass
    return False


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
                                   (Path("/Storage"), Path("/mnt"), Path("/media"), Path("/run/media"),
                                    Path("/srv"), Path("/data")))):
            paths.append(target)
        for path in paths:
            try:
                root = candidate(path, row, disks)
            except OSError:
                continue
            if root:
                try:
                    base = install_base(path, root["_mount"])
                    root["_install_base"] = str(base)
                    root["installPath"] = str(base / "Applications" / "Immich")
                except (OSError, Blocked):
                    root["installPath"] = None
                    if path == target and path != home and needs_storage_access(path, root["_mount"]):
                        root["needsStorageAccess"] = True
                if path == home and not row.get("label"):
                    root["name"] = "System storage" if target == Path("/") else "Home storage"
                candidates.append(root)
    return sorted(candidates, key=lambda c: (c["path"] != str(home), c["path"]))[:64]


def selected(config, roots):
    result = {}
    for role in ("database", "media"):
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


def staged_project_name(claim):
    require(re.fullmatch(r"[a-f0-9]{32}", claim["jobId"]), "Invalid Immich installation identity.")
    return ".nexora-immich-" + claim["jobId"]


def sync_directory(fd):
    descriptor = os.open(".", os.O_DIRECTORY | os.O_RDONLY | os.O_NOFOLLOW, dir_fd=fd)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def clear_staged_project(parent_fd, mount, claim):
    name = staged_project_name(claim)
    try:
        os.stat(name, dir_fd=parent_fd, follow_symlinks=False)
    except FileNotFoundError:
        return
    with directory(name, mount, parent=parent_fd) as staged:
        info = os.fstat(staged)
        require(info.st_uid == os.getuid() and not info.st_mode & 0o077,
                "The unpublished Immich directory is not owned by the enrolled account.")
        names = os.listdir(f"/proc/self/fd/{staged}")
        require(not names or names == [".nexora-installation"],
                "Unexpected contents in the unpublished Immich directory.")
        if names:
            marker = Path(f"/proc/self/fd/{staged}/.nexora-installation")
            expected = json.dumps(claim, separators=(",", ":")).encode()
            require(expected.startswith(read_file(marker)), "The unpublished Immich marker does not match.")
            os.unlink(marker.name, dir_fd=staged)
        require(os.path.samestat(info, os.stat(name, dir_fd=parent_fd, follow_symlinks=False)),
                "The unpublished Immich directory changed during cleanup.")
        os.rmdir(name, dir_fd=parent_fd)
        sync_directory(parent_fd)


def publish_project(parent_fd, mount, name, claim):
    # Do not expose the final path until its ownership marker has reached disk.
    # RENAME_NOREPLACE protects an existing directory even if it appeared since preflight.
    staging = staged_project_name(claim)
    clear_staged_project(parent_fd, mount, claim)
    with directory(staging, mount, parent=parent_fd, create=True) as staged:
        marker = Path(f"/proc/self/fd/{staged}/.nexora-installation")
        with marker.open("x") as file:
            os.fchmod(file.fileno(), 0o600)
            json.dump(claim, file, separators=(",", ":"))
            file.flush()
            os.fsync(file.fileno())
        sync_directory(staged)
        rename_noreplace = ctypes.CDLL(None, use_errno=True).renameat2
        if rename_noreplace(parent_fd, os.fsencode(staging), parent_fd, os.fsencode(name), 1):
            error = ctypes.get_errno()
            raise OSError(error, os.strerror(error))
        sync_directory(parent_fd)


@contextmanager
def single_locations(config, roots, job_id, *, create):
    require(config["media"] == config["database"],
            "Select one installation drive.")
    root = next((item for item in roots if item["id"] == config["media"]), None)
    require(root is not None, "The selected installation drive is missing or its identity changed.")
    mount = root["_mount"]
    base = install_base(Path(root["path"]), mount)
    require(root.get("_install_base", str(base)) == str(base), "The selected storage layout changed.")
    project = base / "Applications" / "Immich"
    paths = {role: project / name for role, name in (
        ("config", "config"), ("media", "library"), ("database", "database"), ("model_cache", "model-cache"),
    )}
    with ExitStack() as stack:
        root_fd = stack.enter_context(directory(Path(root["path"]), mount))
        base_fd = root_fd if str(base) == root["path"] else stack.enter_context(directory(base.name, mount, parent=root_fd))
        require(os.path.samestat(os.fstat(base_fd), base.lstat()), "The selected application directory changed.")
        parent = project.parent
        if not job_id and not os.path.lexists(parent):
            yield paths
            return
        parent_fd = stack.enter_context(directory(parent.name, mount, parent=base_fd,
            create=create and not os.path.lexists(parent)))
        parent_info = os.fstat(parent_fd)
        require(parent_info.st_uid == os.getuid() and not parent_info.st_mode & 0o022
                and os.path.samestat(parent_info, parent.lstat()),
                "Applications must be a safe directory owned by the rootless Podman account.")
        if not job_id:
            require(not os.path.lexists(project), "Immich already has data on this drive.")
            yield paths
            return
        claim = {"jobId": job_id, "mount": root["id"]}
        if create and not os.path.lexists(project):
            publish_project(parent_fd, mount, project.name, claim)
        project_fd = stack.enter_context(directory(project.name, mount, parent=parent_fd))
        info = os.fstat(project_fd)
        require(info.st_uid == os.getuid() and not info.st_mode & 0o077
                and os.path.samestat(info, project.lstat()), "Unsafe Immich application directory.")
        marker = Path(f"/proc/self/fd/{project_fd}/.nexora-installation")
        require(json.loads(read_file(marker)) == claim, "Existing data belongs to another Immich installation.")
        for path in paths.values():
            child = stack.enter_context(directory(path.name, mount, parent=project_fd,
                create=create and not os.path.lexists(path)))
            require(os.path.samestat(os.fstat(child), path.lstat()), "A selected Immich directory changed.")
        yield paths


@contextmanager
def locations(config, roots, job_id=None, *, create=False):
    """Preflight without writes, or create/verify exclusively claimed private data directories."""
    if config.get("layout") == 2:
        with single_locations(config, roots, job_id, create=create) as paths:
            yield paths
        return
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


def erase_installation(project, identity, claim):
    """Delete a verified one-drive installation without following links or mounts."""
    require(project.name == "Immich" and project.parent.name == "Applications"
            and project.resolve(strict=True) == project, "The dedicated Immich directory could not be verified.")
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    parent = os.open(project.parent, flags)
    try:
        fd = os.open(project.name, flags, dir_fd=parent)
        try:
            info = os.fstat(fd)
            mount = mounted_id(fd)
            require((info.st_dev, info.st_ino) == identity and mounted_id(parent) == mount
                    and info.st_uid == os.geteuid() and not info.st_mode & 0o077,
                    "The dedicated Immich directory changed before deletion.")
            marker = Path(f"/proc/self/fd/{fd}/.nexora-installation")
            require(json.loads(read_file(marker)) == claim, "The Immich installation marker has changed.")
            names = set(os.listdir(fd))
            require(names <= {".nexora-installation", "config", "library", "database", "model-cache"},
                    "Unexpected files are present beside the dedicated Immich data folders.")

            def walk(directory_fd, names, *, remove):
                for name in names:
                    child = os.open(name, os.O_PATH | os.O_NOFOLLOW, dir_fd=directory_fd)
                    try:
                        info = os.fstat(child)
                        require(mounted_id(child) == mount, "A mounted filesystem is nested in the Immich data.")
                        if stat.S_ISDIR(info.st_mode):
                            opened = os.open(".", flags, dir_fd=child)
                            try:
                                walk(opened, os.listdir(opened), remove=remove)
                            finally:
                                os.close(opened)
                        if remove:
                            require(os.path.samestat(info, os.stat(name, dir_fd=directory_fd, follow_symlinks=False)),
                                    "An Immich data entry changed during deletion.")
                            if stat.S_ISDIR(info.st_mode):
                                os.rmdir(name, dir_fd=directory_fd)
                            else:
                                os.unlink(name, dir_fd=directory_fd)
                    finally:
                        os.close(child)

            dedicated = names - {".nexora-installation"}
            walk(fd, dedicated, remove=False)
            walk(fd, dedicated, remove=True)
            require(os.listdir(fd) == [".nexora-installation"] and
                    os.path.samestat(os.fstat(fd), os.stat(project.name, dir_fd=parent, follow_symlinks=False)),
                    "The Immich directory changed during deletion.")
            os.unlink(".nexora-installation", dir_fd=fd)
            os.rmdir(project.name, dir_fd=parent)
            os.fsync(parent)
        finally:
            os.close(fd)
    finally:
        os.close(parent)


if __name__ == "__main__":
    # Podman unshare maps the backed-up PostgreSQL ownership into the enrolled
    # account's namespace. This process has no host-root authority.
    project, device, inode, job, mount = sys.argv[1:]
    erase_installation(Path(project), (int(device), int(inode)), {"jobId": job, "mount": mount})
