#!/usr/bin/python3 -I
"""Create one private Files directory on a verified local data mount."""

import argparse
from contextlib import contextmanager
import errno
import os
import pwd
import re
import secrets
import stat
import sys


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
    if (account.pw_uid in (0, 65534) or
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
    return (any(volume == root or volume.startswith(root + "/") for root in DATA_ROOTS) and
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
                if target == volume and fields[separator + 1] in LOCAL_FILESYSTEMS and "ro" not in flags:
                    return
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
        raise AccessError(f"Review {path!r}. The folder was created, but UID {account.pw_uid} access could not be verified.")


def verify_operations(folder_fd):
    scratch = ".nexora-access-" + secrets.token_hex(12)
    os.mkdir(scratch, 0o700, dir_fd=folder_fd)
    fd = os.open(scratch, DIRECTORY, dir_fd=folder_fd)
    try:
        os.mkdir("destination", 0o700, dir_fd=fd)
        destination = os.open("destination", DIRECTORY, dir_fd=fd)
        try:
            file = os.open("create", os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600, dir_fd=fd)
            os.close(file)
            os.rename("create", "renamed", src_dir_fd=fd, dst_dir_fd=fd)
            os.rename("renamed", "moved", src_dir_fd=fd, dst_dir_fd=destination)
            os.unlink("moved", dir_fd=destination)
        finally:
            for directory, name in ((fd, "create"), (fd, "renamed"), (destination, "moved")):
                try:
                    os.unlink(name, dir_fd=directory)
                except FileNotFoundError:
                    pass
            os.close(destination)
    finally:
        try:
            os.rmdir("destination", dir_fd=fd)
        except FileNotFoundError:
            pass
        os.close(fd)
        os.rmdir(scratch, dir_fd=folder_fd)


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
