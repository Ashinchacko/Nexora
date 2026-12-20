#!/usr/bin/python3 -I
"""Grant a paired account access to a verified data mount or a legacy private child."""

import argparse
from contextlib import contextmanager
import errno
import json
import os
import pwd
import re
import secrets
import stat
import subprocess
import sys
from uuid import UUID


DATA_ROOTS = ("/Storage", "/mnt", "/media", "/run/media", "/srv", "/data")
LOCAL_FILESYSTEMS = {"btrfs", "ext2", "ext3", "ext4", "f2fs", "xfs"}
DIRECTORY = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC
CONTROL = re.compile(r"[\x00-\x1f\x7f-\x9f\ufffd]")


class AccessError(RuntimeError):
    pass


def account_for(username, uid=None, gid=None):
    if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_-]{0,31}", username) or username == "nexora":
        raise AccessError("Select the paired Linux account.")
    account = pwd.getpwnam(username)
    if (account.pw_uid < 1000 or account.pw_uid == 65534 or account.pw_gid == 0 or
            (uid is not None and uid != account.pw_uid) or (gid is not None and gid != account.pw_gid)):
        raise AccessError("The paired Linux account or its numeric IDs changed.")
    return account


def valid_folder(name):
    return (bool(name) and name == name.strip() and len(os.fsencode(name)) <= 255 and
            name.lower() not in {"nexora-apps", "authorized_keys", "authorized_keys2",
                                 "id_rsa", "id_dsa", "id_ed25519", "id_ecdsa"} and
            not name.lower().endswith((".key", ".p12", ".pfx", ".pem")) and
            not name.startswith(".") and "/" not in name and "\\" not in name and not CONTROL.search(name))


def valid_volume(volume):
    return (isinstance(volume, str) and any(volume == root or volume.startswith(root + "/") for root in DATA_ROOTS) and
            all(part and part not in (".", "..") for part in volume[1:].split("/")) and
            not CONTROL.search(volume) and len(os.fsencode(volume)) <= 2048)


def mount_id(fd):
    with open(f"/proc/self/fdinfo/{fd}", encoding="ascii") as info:
        for line in info:
            if line.startswith("mnt_id:"):
                return int(line.split()[1])
    raise AccessError("Linux mount IDs are unavailable.")


def verify_mount(fd, volume, expected):
    if mount_id(fd) == expected and os.readlink(f"/proc/self/fd/{fd}") == volume:
        with open("/proc/self/mountinfo", encoding="utf-8", errors="surrogateescape") as info:
            for line in info:
                fields = line.split()
                if int(fields[0]) != expected:
                    continue
                separator = fields.index("-", 6)
                target = re.sub(r"\\([0-7]{3})", lambda match: chr(int(match[1], 8)), fields[4])
                flags = set(fields[5].split(",")) | set(fields[separator + 3].split(","))
                if (target == volume and fields[separator + 1] in LOCAL_FILESYSTEMS
                        and "rw" in flags and not flags & {"ro", "degraded"}):
                    return fields[separator + 1]
    raise AccessError("The expected writable data mount is unavailable. Refresh Files and try again.")


@contextmanager
def open_directory(path):
    fd = os.open("/", DIRECTORY | os.O_PATH)
    try:
        for part in path[1:].split("/"):
            child = os.open(part, DIRECTORY | os.O_PATH, dir_fd=fd)
            os.close(fd)
            fd = child
        yield fd
    finally:
        os.close(fd)


def probe(path, expected, account):
    # Reopen the full path with the original SSH account's credentials. A root-opened
    # destination could succeed even when the account cannot traverse an ancestor.
    child = os.fork()
    if child == 0:
        try:
            os.initgroups(account.pw_name, account.pw_gid)
            os.setgid(account.pw_gid)
            os.setuid(account.pw_uid)
            with open_directory(path) as fd:
                if mount_id(fd) != expected:
                    raise AccessError("Storage mount changed during verification.")
                verify_operations(fd)
        except (AccessError, OSError) as exc:
            print(f"Storage verification as UID {account.pw_uid} failed: {exc}", file=sys.stderr, flush=True)
            os._exit(1)
        except BaseException:
            os._exit(1)
        os._exit(0)
    _, status = os.waitpid(child, 0)
    if status != 0:
        raise AccessError(f"Review {path!r}. UID {account.pw_uid} access could not be verified.")


@contextmanager
def _probe_directory(parent, name):
    os.mkdir(name, 0o700, dir_fd=parent)
    fd = os.open(name, DIRECTORY | os.O_PATH, dir_fd=parent)
    try:
        info = os.fstat(fd)
        if (info.st_uid != os.geteuid() or info.st_mode & 0o077 or mount_id(fd) != mount_id(parent)):
            raise AccessError("The storage test directory changed.")
        try:
            yield fd
        finally:
            if os.path.samestat(info, os.stat(name, dir_fd=parent, follow_symlinks=False)):
                os.rmdir(name, dir_fd=parent)
            else:
                raise AccessError("The storage test directory was replaced.")
    finally:
        os.close(fd)


def verify_operations(folder_fd):
    if not os.access(f"/proc/self/fd/{folder_fd}", os.R_OK | os.W_OK | os.X_OK):
        raise AccessError("The SSH account cannot read, write and traverse the storage directory.")
    scratch = ".nexora-access-" + secrets.token_hex(12)
    with _probe_directory(folder_fd, scratch) as fd, _probe_directory(fd, "destination") as destination:
        file = os.open("create", os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600, dir_fd=fd)
        directory, name = fd, "create"
        try:
            try:
                os.write(file, b"Nexora storage access check")
            finally:
                os.close(file)
            os.rename("create", "renamed", src_dir_fd=fd, dst_dir_fd=fd)
            name = "renamed"
            os.rename("renamed", "moved", src_dir_fd=fd, dst_dir_fd=destination)
            directory, name = destination, "moved"
        finally:
            os.unlink(name, dir_fd=directory)


def _tool(*args, fd=None, data=None):
    try:
        result = subprocess.run(args, input=data, capture_output=True, encoding="utf-8", timeout=10,
                                env={"PATH": "/usr/bin:/usr/sbin", "LC_ALL": "C.UTF-8"},
                                pass_fds=() if fd is None else (fd,))
    except (subprocess.TimeoutExpired, UnicodeError) as exc:
        raise AccessError("Unable to verify storage identity or permissions.") from exc
    if result.returncode:
        raise AccessError(f"{os.path.basename(args[0])} could not verify or configure the storage mount.")
    return result.stdout


def mount_identity(volume, expected):
    """Read an exact writable mount, rejecting aliases of system and other non-data filesystems."""
    if not valid_volume(volume) or type(expected) is not int or expected <= 0:
        raise AccessError("Choose a mounted local data volume.")
    raw = _tool("/usr/bin/findmnt", "--json", "--list", "--types", ",".join(sorted(LOCAL_FILESYSTEMS)),
                "--output", "TARGET,FSTYPE,UUID,FSROOT,OPTIONS,ID")
    try:
        rows = json.loads(raw)["filesystems"]
        row, = [entry for entry in rows if entry["target"] == volume]
        identity = UUID(row["uuid"])
        fsid = str(identity)
        root = row["fsroot"]
        flags = set(row["options"].split(","))
        if (not identity.int or int(row["id"]) != expected or row["fstype"] not in LOCAL_FILESYSTEMS
                or not root.startswith("/") or CONTROL.search(root) or "rw" not in flags
                or flags & {"ro", "degraded", "noacl"} or (row["fstype"] != "btrfs" and root != "/")
                or any(other is not row and (other.get("uuid") or "").lower() == fsid
                       and (other["fsroot"] == root or not valid_volume(other["target"])) for other in rows)):
            raise ValueError
    except (ValueError, TypeError, KeyError, AttributeError) as exc:
        raise AccessError("The writable data filesystem UUID, mount or subvolume could not be verified.") from exc
    return fsid, root


def access_acl(fd):
    """Numeric access entries only. Default (inheritance) ACLs are separate."""
    raw = _tool("/usr/bin/getfacl", "-acnpE", "--", f"/proc/self/fd/{fd}", fd=fd)
    entries = {}
    for line in raw.splitlines():
        if not line:
            continue
        match = re.fullmatch(r"((?:user|group):[0-9]*|(?:mask|other):):([r-][w-][x-])", line)
        if not match or match[1] in entries:
            raise AccessError("Unexpected access ACL.")
        entries[match[1]] = match[2]
    if not {"user:", "group:", "other:"}.issubset(entries):
        raise AccessError("Incomplete access ACL.")
    return entries


def _with_user(entries, uid):
    # Opening the mask without reducing previously masked entries would silently
    # grant rights to unrelated users or groups.
    updated = entries.copy()
    mask = entries.get("mask:", "rwx")
    for key, rights in entries.items():
        if key.startswith("group:") or (key.startswith("user:") and key != "user:"):
            updated[key] = "".join(bit if bit == allowed else "-" for bit, allowed in zip(rights, mask))
    updated[f"user:{uid}"] = "rwx"
    updated["mask:"] = "rwx"
    return updated


def _set_acl(fd, entries):
    body = "".join(f"{key}:{rights}\n" for key, rights in entries.items())
    _tool("/usr/bin/setfacl", "--no-mask", "--set-file=-", "--", f"/proc/self/fd/{fd}", fd=fd, data=body)


def grant_root(volume, expected, account, fsid, subvolume):
    """Only touch the pinned mount's access ACL. Callers serialize storage operations."""
    if not valid_volume(volume) or type(expected) is not int or expected <= 0:
        raise AccessError("Choose a mounted local data volume.")
    with open_directory(volume) as fd:
        def check():
            filesystem = verify_mount(fd, volume, expected)
            if filesystem == "btrfs" and os.fstat(fd).st_ino != 256:
                raise AccessError("Storage access requires a Btrfs subvolume root.")
            if mount_identity(volume, expected) != (fsid, subvolume):
                raise AccessError("Storage UUID or subvolume changed. Refresh Files before retrying.")

        check()
        info = os.fstat(fd)
        if info.st_uid != 0:
            raise AccessError("Access setup requires an administrator-owned mount root.")
        # Unsupported filesystems must fail before setfacl could fall back to chmod.
        try:
            os.getxattr(f"/proc/self/fd/{fd}", "system.posix_acl_access")
        except OSError as exc:
            if exc.errno != errno.ENODATA:
                raise
        original = access_acl(fd)
        updated = _with_user(original, account.pw_uid)
        check()
        if access_acl(fd) != original:
            raise AccessError("Storage permissions changed during access setup.")
        try:
            if original != updated:
                _set_acl(fd, updated)
            if access_acl(fd) != updated:
                raise AccessError("The new storage ACL could not be verified.")
            check()
            probe(volume, expected, account)
            check()
        except BaseException:
            # A detached descriptor still names the original filesystem, never
            # the backing directory. Do not overwrite a concurrent ACL edit.
            if original != updated and access_acl(fd) == updated:
                _set_acl(fd, original)
            raise


def grant(volume, expected, account, folder):
    if not valid_volume(volume) or expected <= 0 or not valid_folder(folder):
        raise AccessError("Choose a verified local data mount and a visible Files folder name.")
    path = volume + "/" + folder
    if len(os.fsencode(path)) > 2048:
        raise AccessError("The Files folder path is too long.")
    with open_directory(volume) as parent:
        verify_mount(parent, volume, expected)
        info = os.fstat(parent)
        if info.st_uid != 0 or info.st_mode & 0o022:
            raise AccessError("This setup requires an administrator-owned mount root without group or other write access.")
        # mkdir fails on any existing entry, including a symlink. No ownership or permission changes
        # are applied to the mount root or to a pre-existing child.
        try:
            os.mkdir(folder, 0o700, dir_fd=parent)
        except FileExistsError as exc:
            raise AccessError(f"{path!r} already exists. Its permissions were preserved.") from exc
        fd = os.open(folder, DIRECTORY, dir_fd=parent)
        try:
            info = os.fstat(fd)
            if mount_id(fd) != expected or info.st_uid != 0 or stat.S_IMODE(info.st_mode) & 0o077:
                raise AccessError("The newly created folder changed before access could be configured.")
            for attribute in ("system.posix_acl_default", "system.posix_acl_access"):
                try:
                    os.removexattr(fd, attribute)
                except OSError as exc:
                    if exc.errno not in (errno.ENODATA, errno.ENOTSUP):
                        raise
            os.fchmod(fd, 0o700)
            os.fchown(fd, account.pw_uid, account.pw_gid)
            os.fsync(fd)
        finally:
            os.close(fd)
    probe(path, expected, account)
    print(f"Created {path!r} for {account.pw_name} (UID {account.pw_uid}, mode 0700). "
          "Create, rename, move and delete verified.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("volume")
    parser.add_argument("mount_id", type=int)
    parser.add_argument("username")
    parser.add_argument("uid", type=int)
    parser.add_argument("gid", type=int)
    parser.add_argument("folder")
    args = parser.parse_args()
    if os.geteuid() != 0 or not sys.stdin.isatty():
        raise AccessError("Run this reviewed command with sudo from an interactive Terminal.")
    os.umask(0o077)
    grant(args.volume, args.mount_id, account_for(args.username, args.uid, args.gid), args.folder)


if __name__ == "__main__":
    try:
        main()
    except (AccessError, OSError, KeyError) as exc:
        sys.exit(f"Nexora Files storage access: {exc}")
