"""Verify and mount only the installer's Btrfs pool. No formatting here."""

import json
import os
from pathlib import Path
import re
import stat
import tempfile
from contextlib import contextmanager
from uuid import UUID

from common import LABEL, OPTIONS, SUBVOL, TARGET, StorageError, run


FSTAB = Path("/etc/fstab")
RUNTIME = Path("/run")
MOUNT_COLUMNS = "TARGET,SOURCE,FSTYPE,UUID,FSROOT,OPTIONS,ID"


def _check(condition, message):
    if not condition:
        raise StorageError(message)


def _uuid(value):
    try:
        result = UUID(value)
    except (TypeError, ValueError, AttributeError) as exc:
        raise StorageError("Invalid storage filesystem UUID.") from exc
    _check(str(result) == value.lower() and result.int, "Invalid storage filesystem UUID.")
    return str(result)


def _records(key, *command):
    try:
        rows = json.loads(run(*command))[key]
        if not isinstance(rows, list) or not all(isinstance(r, dict) for r in rows):
            raise TypeError
        return rows
    except (KeyError, ValueError, TypeError) as exc:
        raise StorageError(f"Invalid inventory from {command[0]}.") from exc


def _inventory():
    return _records("blockdevices", "lsblk", "--json", "--list", "--paths",
                    "--output", "PATH,FSTYPE,LABEL,UUID")


def _members(devices, uuid):
    rows = [row for row in devices if row.get("label") == LABEL or
            (row.get("uuid") or "").lower() == uuid]
    _check(rows and all(row.get("fstype") == "btrfs" and row.get("label") == LABEL
                        and (row.get("uuid") or "").lower() == uuid
                        and str(row.get("path")).startswith("/dev/") for row in rows),
           "Partial or conflicting storage label, UUID or filesystem. Manual review required.")
    return {os.path.realpath(row["path"]) for row in rows}


def _mounts(target=None):
    args = ("--mountpoint", str(target)) if target else ()
    return _records("filesystems", "findmnt", "--json", "--list", "--output",
                    MOUNT_COLUMNS, *args)


def _mounted(target, uuid, root):
    rows = _mounts(target)
    _check(len(rows) == 1, f"Expected exactly one mount at {target}.")
    m = rows[0]
    opts = set((m.get("options") or "").split(","))
    _check(m.get("target") == str(target) and m.get("fstype") == "btrfs"
           and (m.get("uuid") or "").lower() == uuid and m.get("fsroot") == root
           and m.get("id") and "rw" in opts and "ro" not in opts and "degraded" not in opts,
           f"Unexpected filesystem, UUID, subvolume or mount mode at {target}.")
    return m["id"]


def _directory(path, mounted=False):
    try:
        st = path.lstat()
    except FileNotFoundError:
        return False
    _check(stat.S_ISDIR(st.st_mode) and st.st_uid == os.geteuid() and not st.st_mode & 0o002,
           f"Unsafe storage directory {path}. Check owner, permissions and symlinks.")
    if mounted and st.st_mode & 0o020:
        # Provisioning imports pool without installing optional Files modules.
        import storage_access
        # Extended ACLs report their mask in the group bits. Confirm it is
        # a named-user grant, not a group-writable directory.
        try:
            with storage_access.open_directory(str(path)) as fd:
                acl = storage_access.access_acl(fd)
        except storage_access.AccessError as exc:
            raise StorageError("Could not inspect storage root permissions.") from exc
        _check("mask:" in acl and any(k.startswith("user:") and k != "user:" for k in acl)
               and not any("w" in rights for k, rights in acl.items() if k.startswith("group:")),
               "Unexpected writable group permission on the mounted pool.")
    else:
        _check(not st.st_mode & 0o020,
               f"Unsafe storage directory {path}. Check owner, permissions and symlinks.")
    return True


def _check_target(mounted=False):
    path = Path(TARGET)
    _directory(path.parent)
    if _directory(path, mounted=mounted) and not mounted:
        _check(not any(path.iterdir()), f"{TARGET} must be empty before mounting.")


def _entry(uuid):
    return f"UUID={uuid} {TARGET} btrfs {OPTIONS} 0 0"


def _read_fstab():
    st = FSTAB.lstat()
    _check(stat.S_ISREG(st.st_mode) and st.st_uid == os.geteuid() and not st.st_mode & 0o022,
           "Unsafe fstab owner, permissions or file type.")
    return FSTAB.read_bytes(), st


def _conflicts(data, uuid=None, paths=()):
    matches = []
    sources = {f"LABEL={LABEL}", f"/dev/disk/by-label/{LABEL}"}
    if uuid:
        sources.update((f"UUID={uuid}", f"/dev/disk/by-uuid/{uuid}", *paths))
    for line in data.decode(errors="surrogateescape").splitlines():
        fields = line.split("#", 1)[0].split()
        if len(fields) < 2:
            continue
        source, target = [re.sub(r"\\([0-7]{3})", lambda m: chr(int(m[1], 8)), x.strip("\"'"))
                          for x in fields[:2]]
        target = os.path.normpath(target)
        if (target == TARGET or target.startswith(TARGET + "/") or source in sources
                or (uuid and source.lower() == f"uuid={uuid}")
                or (source.startswith("/dev/") and os.path.realpath(source) in paths)):
            matches.append(fields)
    return matches


def _check_fstab(uuid, paths):
    rows = _conflicts(_read_fstab()[0], uuid, paths)
    _check(rows == [_entry(uuid).split()], "Missing, duplicate or conflicting storage fstab entry.")
    run("findmnt", "--verify", "--tab-file", str(FSTAB))


def _verify_pool(target, uuid, paths, mode=None):
    info = run("btrfs", "filesystem", "show", "--raw", str(target))
    header = re.search(r"^Label:\s*'([^']*)'\s+uuid:\s*(\S+)\s*$", info, re.M)
    count = re.search(r"Total devices\s+(\d+)", info)
    members = re.findall(r"^\s*devid\s+\d+\s+size\s+\d+\s+used\s+\d+\s+path\s+(.+?)\s*$", info, re.M)
    _check(header and header[1] == LABEL and header[2].lower() == uuid and count
           and int(count[1]) == len(members) == len(paths)
           and {os.path.realpath(member) for member in members} == paths,
           "Btrfs label, UUID or member verification failed.")
    usage = run("btrfs", "filesystem", "usage", "--raw", str(target))
    missing = re.search(r"Device missing:\s*(\d+)\s*$", usage, re.M)
    _check(missing and int(missing[1]) == 0, "Missing Btrfs devices or unreadable usage.")
    profiles = re.findall(r"^\s*(Data|Metadata),\s*([^:]+):", usage, re.M | re.I)
    kinds = {kind.lower() for kind, _ in profiles}
    levels = {level.strip().lower() for _, level in profiles}
    _check(kinds == {"data", "metadata"} and len(levels) == 1,
           "Mixed or missing Btrfs data and metadata profiles.")
    level = levels.pop()
    _check(level in ("raid1", "raid10") and (mode is None or mode == level)
           and len(paths) >= (4 if level == "raid10" else 2),
           "Unexpected Btrfs profile or insufficient member count.")
    return level


def _verify_subvolume(target):
    info = run("btrfs", "subvolume", "show", str(target))
    name = re.search(r"^\s*Name:\s*(\S+)", info, re.M)
    parent = re.search(r"^\s*Top level ID:\s*(\d+)", info, re.M)
    _check(name and name[1] == SUBVOL and parent and parent[1] == "5",
           "Missing or unexpected main storage subvolume.")


def _verify_final(uuid, paths, mode=None, report=True):
    mount_id = _mounted(TARGET, uuid, "/" + SUBVOL)
    _check_fstab(uuid, paths)
    _check(_members(_inventory(), uuid) == paths, "Storage inventory changed.")
    level = _verify_pool(TARGET, uuid, paths, mode)
    _verify_subvolume(TARGET)
    vfs = os.statvfs(TARGET)
    total = vfs.f_blocks * vfs.f_frsize
    available = vfs.f_bavail * vfs.f_frsize
    _check(0 <= available <= total and total > 0, "Invalid storage capacity.")
    _check(_mounted(TARGET, uuid, "/" + SUBVOL) == mount_id, "Storage mount changed.")
    if report:
        print(f"Btrfs {level.upper()} · {LABEL}\nUUID {uuid}\nMembers {', '.join(sorted(paths))}\n"
              f"Usable {total / 2**30:.2f} GiB · Available {available / 2**30:.2f} GiB\n"
              f"Subvolume {SUBVOL} · Mount {TARGET}\nPersistence verified in {FSTAB}. "
              "Storage verification passed.")


def _existing(report):
    devices = _inventory()
    labelled = [row for row in devices if row.get("label") == LABEL]
    rows = _mounts()
    at_target = [row for row in rows if row.get("target") == TARGET]
    _check(not any(str(row.get("target")).startswith(TARGET + "/") for row in rows),
           "There are other mounts below the storage target.")
    if not labelled:
        _check(not at_target and not _conflicts(_read_fstab()[0]),
               "Storage mount or fstab conflict. Manual review required.")
        _check_target()
        run("findmnt", "--verify", "--tab-file", str(FSTAB))
        return False
    uuid = _uuid(labelled[0].get("uuid"))
    paths = _members(devices, uuid)
    _check(len(at_target) == 1 and not any(
        (row.get("uuid") or "").lower() == uuid and row.get("target") != TARGET for row in rows),
        "Existing pool is unmounted or mounted elsewhere. Manual review required.")
    _check_target(mounted=True)
    _verify_final(uuid, paths, report=report)
    return True


def inspect_existing() -> bool:
    """Fail closed on partial storage or conflicting configuration."""
    return _existing(True)


def assert_storage_mounted():
    """For future writers. This function never creates or mounts storage."""
    _check(_existing(False), "Storage is not configured or mounted.")


def _stage(data, st, prefix):
    fd, path = tempfile.mkstemp(dir=FSTAB.parent, prefix=prefix)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(data)
            stream.flush()
            os.fchown(fd, st.st_uid, st.st_gid)
            os.fchmod(fd, stat.S_IMODE(st.st_mode))
            os.fsync(fd)
        return Path(path)
    except BaseException:
        Path(path).unlink(missing_ok=True)
        raise


def _replace(path):
    os.replace(path, FSTAB)
    fd = os.open(FSTAB.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


@contextmanager
def _new_mount(target, uuid, root, *args):
    _check(not any(row.get("target") == str(target) or
                   str(row.get("target")).startswith(str(target) + "/") for row in _mounts()),
           f"Refusing to overmount {target}.")
    _check(_directory(Path(target)) and not any(Path(target).iterdir()),
           f"Mount directory {target} is absent or no longer empty.")
    mount_id = None
    try:
        run("mount", *args, str(target))
        mount_id = _mounted(target, uuid, root)
        yield mount_id
    except BaseException:
        # A terminated mount process can leave a successfully mounted filesystem.
        # Only clean up our exact UUID and subvolume at the previously empty path.
        if any(row.get("target") == str(target) for row in _mounts()):
            current_id = _mounted(target, uuid, root)
            _check(mount_id is None or current_id == mount_id,
                   f"Mount was replaced. Leaving {target} untouched.")
            run("umount", str(target))
        raise


def create_mount(uuid: str, mode: str, paths: list[str]):
    """Complete a freshly created filesystem. Never reformat it on failure."""
    uuid = _uuid(uuid)
    expected = {os.path.realpath(path) for path in paths}
    _check(mode in ("raid1", "raid10") and len(paths) == len(expected)
           and len(expected) >= (4 if mode == "raid10" else 2),
           "Invalid member count or Btrfs profile.")
    _check(_members(_inventory(), uuid) == expected, "Unexpected devices after formatting.")
    _check_target()
    _check(not any((row.get("uuid") or "").lower() == uuid or row.get("target") == TARGET
                   for row in _mounts()), "Pool or storage target is already mounted.")
    original, st = _read_fstab()
    _check(not _conflicts(original, uuid, expected), "Conflicting fstab entry.")
    private = Path(tempfile.mkdtemp(prefix="nexora-pool-", dir=RUNTIME))
    top = private / "top"
    top.mkdir(mode=0o700)
    try:
        with _new_mount(top, uuid, "/", "-t", "btrfs", "-o", "rw,subvolid=5", "UUID=" + uuid) as top_id:
            _verify_pool(top, uuid, expected, mode)
            _check(not os.path.lexists(top / SUBVOL), "Storage subvolume already exists.")
            # Preserve the normal traversal policy for a new installer pool.
            previous_umask = os.umask(0o022)
            try:
                run("btrfs", "subvolume", "create", str(top / SUBVOL))
            finally:
                os.umask(previous_umask)
            _verify_subvolume(top / SUBVOL)
            _check(_mounted(top, uuid, "/") == top_id, "Temporary mount changed.")
            run("umount", str(top))
    finally:
        # rmdir is deliberately non-recursive. Never clean up the contents of a pool.
        if not os.path.ismount(top):
            top.rmdir()
            private.rmdir()
    target = Path(TARGET)
    try:
        target.parent.mkdir(mode=0o755)
    except FileExistsError:
        pass
    else:
        target.parent.chmod(0o755)
    _directory(target.parent)
    target.mkdir(mode=0o755, exist_ok=True)
    _check_target()
    backup = _stage(original, st, "fstab.nexora-backup-")
    print(f"Original fstab backed up to {backup}")
    updated = original + (b"\n" if original and not original.endswith(b"\n") else b"")
    updated += (_entry(uuid) + "\n").encode()
    candidate = _stage(updated, st, ".fstab.nexora-")
    try:
        run("findmnt", "--verify", "--tab-file", str(candidate))
        latest, latest_stat = _read_fstab()
        _check(latest == original and os.path.samestat(latest_stat, st)
               and latest_stat.st_ctime_ns == st.st_ctime_ns,
               "fstab was edited concurrently. No changes applied.")
        _replace(candidate)
        run("systemctl", "daemon-reload")
        with _new_mount(target, uuid, "/" + SUBVOL):
            _verify_final(uuid, expected, mode)
    except BaseException:
        if not candidate.exists():
            _check(_read_fstab()[0] == updated,
                   f"fstab changed concurrently. Review {backup} before restoring.")
            _replace(_stage(original, st, ".fstab.rollback-"))
            run("systemctl", "daemon-reload")
        raise
    finally:
        candidate.unlink(missing_ok=True)
