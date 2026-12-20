"""Run an administrator-enrolled, encrypted local Restic backup."""

import contextlib
import json
import os
import re
import selectors
import stat
import subprocess
import time

RESTIC = "/usr/bin/restic"
SECRET_DIR = "/etc/nexora/backup-secrets"
ENV = {"PATH": "/usr/bin", "LC_ALL": "C.UTF-8"}
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
HEX_ID = re.compile(r"[0-9a-f]{64}")
MIN_FREE = 128 * 1024 * 1024
FOLDER_TYPES = {"btrfs", "ext4", "xfs", "f2fs"}
PROTECTED = ("/dev", "/proc", "/sys", "/run", "/root", "/etc/nexora", "/var/lib/nexora",
             "/var/lib/nexora-data")


class FolderBackupError(RuntimeError):
    def __init__(self, code):
        super().__init__(code)
        self.error_code = {
            "invalid_backup_path": "configuration_invalid",
            "invalid_backup_configuration": "configuration_invalid",
            "invalid_backup_excludes": "configuration_invalid",
            "invalid_backup_repository": "configuration_invalid",
            "backup_repository_identity": "repository_changed",
            "backup_repository_permissions": "repository_unavailable",
            "backup_repository_mount": "repository_changed",
            "backup_repository_unsafe_entry": "repository_unavailable",
            "backup_repository_scan_limit": "repository_unavailable",
            "backup_password_unavailable": "repository_unavailable",
            "backup_destination_read_only": "destination_unavailable",
            "backup_destination_space": "destination_full",
            "backup_destination_permissions": "destination_unavailable",
            "backup_same_filesystem": "configuration_invalid",
            "backup_source_protected": "configuration_invalid",
            "backup_source_has_nested_mount": "source_changed",
            "backup_source_overlaps_destination": "configuration_invalid",
            "backup_source_incomplete": "source_unavailable",
            "backup_repository_verification_failed": "verification_failed",
        }.get(code, code)


def fail(code):
    raise FolderBackupError(code)


def path_parts(path):
    if not isinstance(path, str) or not path.startswith("/") or len(path.encode()) > 4096:
        fail("invalid_backup_path")
    parts = path.split("/")[1:]
    if not parts or any(part in {"", ".", ".."} or any(ord(ch) < 32 or ord(ch) == 127 for ch in part)
                        for part in parts):
        fail("invalid_backup_path")
    return parts


def beneath(path, anchor):
    return path == anchor or path.startswith(anchor.rstrip("/") + "/")


@contextlib.contextmanager
def open_path(path, directory=True, missing_code="backup_path_unavailable"):
    parts = path_parts(path)
    fd = os.open("/", os.O_RDONLY | os.O_DIRECTORY | os.O_CLOEXEC)
    try:
        for index, part in enumerate(parts):
            flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK
            if directory or index != len(parts) - 1:
                flags |= os.O_DIRECTORY
            try:
                child = os.open(part, flags, dir_fd=fd)
            except OSError:
                fail(missing_code)
            os.close(fd)
            fd = child
        yield fd
    finally:
        os.close(fd)


def fd_path(fd):
    return f"/proc/self/fd/{fd}"


def descriptor_mount(fd):
    with open(f"/proc/self/fdinfo/{fd}", encoding="ascii") as info:
        for line in info:
            key, sep, value = line.partition(":")
            if sep and key == "mnt_id" and value.strip().isdecimal():
                return int(value)
    fail("backup_mount_unverified")


def bounded(command, *, fds=(), cwd=None, timeout=15, collect=True, receive=None):
    output = bytearray()
    ends = time.monotonic() + timeout
    with subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          cwd=cwd, pass_fds=fds, env=ENV) as child, selectors.DefaultSelector() as selector:
        selector.register(child.stdout, selectors.EVENT_READ)
        while True:
            remaining = ends - time.monotonic()
            if remaining <= 0 or not selector.select(remaining):
                child.kill()
                fail("backup_command_timeout")
            data = os.read(child.stdout.fileno(), 65_536)
            if not data:
                break
            if receive is not None:
                try:
                    receive(data)
                except Exception:
                    child.kill()
                    raise
            if collect:
                output.extend(data)
                if len(output) > 4 * 1024 * 1024:
                    child.kill()
                    fail("backup_command_output_limit")
        try:
            code = child.wait(timeout=max(0.1, ends - time.monotonic()))
        except subprocess.TimeoutExpired:
            child.kill()
            fail("backup_command_timeout")
    return code, output


def current_mounts():
    code, output = bounded(["/usr/bin/findmnt", "--json", "--list", "--output", "ID,TARGET,FSTYPE,UUID,FSROOT,VFS-OPTIONS"])
    if code:
        fail("backup_mount_unverified")
    try:
        rows = json.loads(output)["filesystems"]
        if not isinstance(rows, list) or not all(isinstance(row, dict) for row in rows):
            fail("backup_mount_unverified")
        return rows
    except (ValueError, KeyError):
        fail("backup_mount_unverified")


def mounted_row(fd, mounts):
    identifier = descriptor_mount(fd)
    matches = [row for row in mounts if str(row.get("id")) == str(identifier)]
    if len(matches) != 1:
        fail("backup_mount_unverified")
    return matches[0]


def identity(row):
    if not all(isinstance(row.get(key), str) and row[key] for key in ("uuid", "fstype", "fsroot")):
        fail("backup_mount_unverified")
    return {key: row[key] for key in ("uuid", "fstype", "fsroot")}


def mount_identity_fd(fd):
    return identity(mounted_row(fd, current_mounts()))


def assert_identity(fd, expected, mounts, writable=False, mismatch_code="destination_changed"):
    row = mounted_row(fd, mounts)
    actual = identity(row)
    if actual != expected or actual["fstype"] not in FOLDER_TYPES:
        fail(mismatch_code)
    if writable and "rw" not in str(row.get("vfs-options", "")).split(","):
        fail("backup_destination_read_only")
    return row


def assert_same_path(path, fd):
    with open_path(path) as current:
        left, right = os.fstat(current), os.fstat(fd)
        if (left.st_dev, left.st_ino, descriptor_mount(current)) != (
            right.st_dev, right.st_ino, descriptor_mount(fd)
        ):
            fail("backup_path_changed")


def protected_directory(fd):
    attrs = os.fstat(fd)
    if attrs.st_uid != 0 or not stat.S_ISDIR(attrs.st_mode) or attrs.st_mode & 0o077:
        fail("backup_repository_permissions")


def safe_repository_tree(fd):
    """Check previously provisioned paths on removable media before Restic opens them."""
    mount = descriptor_mount(fd)
    remaining = 500_000

    def visit(directory, depth):
        nonlocal remaining
        with os.scandir(directory) as entries:
            for entry in entries:
                remaining -= 1
                if remaining < 0:
                    fail("backup_repository_scan_limit")
                attrs = entry.stat(follow_symlinks=False)
                if attrs.st_uid != 0 or attrs.st_mode & 0o022:
                    fail("backup_repository_permissions")
                if stat.S_ISDIR(attrs.st_mode) and depth < 3:
                    child = os.open(entry.name, os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY | os.O_CLOEXEC,
                                    dir_fd=directory)
                    try:
                        if descriptor_mount(child) != mount:
                            fail("backup_repository_mount")
                        visit(child, depth + 1)
                    finally:
                        os.close(child)
                elif not stat.S_ISREG(attrs.st_mode) or attrs.st_nlink != 1:
                    fail("backup_repository_unsafe_entry")

    visit(fd, 0)


def repository_config(job):
    name = job.get("repository")
    password = job.get("password_file")
    if not isinstance(name, str) or not NAME.fullmatch(name):
        fail("invalid_backup_repository")
    if not isinstance(password, str) or not password.startswith(SECRET_DIR + "/") or not NAME.fullmatch(
        password.removeprefix(SECRET_DIR + "/")
    ):
        fail("backup_password_unavailable")
    return name, password


@contextlib.contextmanager
def password_descriptor(password):
    with open_path(SECRET_DIR) as secrets, open_path(password, directory=False) as key:
        protected_directory(secrets)
        info = os.fstat(key)
        if info.st_uid != 0 or not stat.S_ISREG(info.st_mode) or info.st_mode & 0o077 or not 1 <= info.st_size <= 4096:
            fail("backup_password_unavailable")
        anchored = os.stat(password.removeprefix(SECRET_DIR + "/"), dir_fd=secrets, follow_symlinks=False)
        if (anchored.st_dev, anchored.st_ino) != (info.st_dev, info.st_ino):
            fail("backup_password_unavailable")
        yield key


def restic_args(repo, key):
    return [RESTIC, "--no-cache", "--repo", "local:" + fd_path(repo), "--password-file", fd_path(key)]


@contextlib.contextmanager
def repository(job, *, writable):
    name, password = repository_config(job)
    target = job["destination"]
    with (open_path(target, missing_code="destination_absent") as destination, password_descriptor(password) as key,
          open_path(f"{target}/{name}", missing_code="repository_unavailable") as repo):
        protected_directory(repo)
        mounts = current_mounts()
        assert_identity(destination, job["destination_identity"], mounts, writable=writable)
        if descriptor_mount(repo) != descriptor_mount(destination):
            fail("backup_repository_mount")
        # Resolve the child again relative to the already pinned destination.
        child = os.stat(name, dir_fd=destination, follow_symlinks=False)
        pinned = os.fstat(repo)
        if (child.st_dev, child.st_ino) != (pinned.st_dev, pinned.st_ino):
            fail("backup_path_changed")
        if writable:
            disk = os.fstatvfs(repo)
            if disk.f_bavail * disk.f_frsize < MIN_FREE:
                fail("backup_destination_space")
        safe_repository_tree(repo)
        yield restic_args(repo, key), (repo, key), destination
        assert_same_path(target, destination)
        assert_same_path(f"{target}/{name}", repo)


def repo_id(argv, fds, expected):
    code, output = bounded([*argv, "cat", "config"], fds=fds)
    try:
        found = json.loads(output).get("id") if code == 0 else None
    except (ValueError, AttributeError):
        found = None
    if not isinstance(found, str) or not HEX_ID.fullmatch(found) or (expected is not None and expected != found):
        fail("backup_repository_identity")
    return found


def inspect_folder_repository(job, require_id=True):
    expected = job.get("repository_id")
    if require_id and (not isinstance(expected, str) or not HEX_ID.fullmatch(expected)):
        fail("backup_repository_identity")
    with repository(job, writable=False) as (argv, fds, _):
        return repo_id(argv, fds, expected)


def initialize_folder_repository(job):
    """Create an explicitly requested new repository. Existing directories are untouched."""
    name, password = repository_config(job)
    target = job["destination"]
    if job.get("repository_id"):
        fail("backup_repository_already_enrolled")
    with open_path(target) as destination, password_descriptor(password) as key:
        info = os.fstat(destination)
        if info.st_uid != 0 or info.st_mode & 0o022:
            fail("backup_destination_permissions")
        assert_identity(destination, job["destination_identity"], current_mounts(), writable=True)
        if (space := os.fstatvfs(destination)).f_bavail * space.f_frsize < MIN_FREE:
            fail("backup_destination_space")
        assert_same_path(target, destination)
        try:
            os.mkdir(name, 0o700, dir_fd=destination)
        except FileExistsError:
            fail("backup_repository_exists")
        with open_path(f"{target}/{name}") as repo:
            protected_directory(repo)
            child, pinned = os.stat(name, dir_fd=destination, follow_symlinks=False), os.fstat(repo)
            if descriptor_mount(repo) != descriptor_mount(destination) or (child.st_dev, child.st_ino) != (
                pinned.st_dev, pinned.st_ino
            ):
                fail("backup_path_changed")
            argv, fds = restic_args(repo, key), (repo, key)
            if bounded([*argv, "init"], fds=fds, timeout=120, collect=False)[0]:
                fail("backup_repository_initialization_failed")
            identifier = repo_id(argv, fds, None)
            marker = os.open(".nexora-repository", os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW,
                             0o600, dir_fd=repo)
            with os.fdopen(marker, "w", encoding="ascii") as handle:
                json.dump({"version": 1, "repository_id": identifier}, handle)
                handle.flush()
                os.fsync(handle.fileno())
            os.fsync(repo)
            assert_same_path(target, destination)
            assert_same_path(f"{target}/{name}", repo)
            return identifier


def verify_folder(job, progress):
    expected = job.get("repository_id")
    if not isinstance(expected, str) or not HEX_ID.fullmatch(expected):
        fail("backup_repository_identity")
    progress("checking_destination")
    with repository(job, writable=True) as (argv, fds, _):
        repo_id(argv, fds, expected)
        progress("verifying")
        if bounded([*argv, "check"], fds=fds, timeout=7200, collect=False)[0]:
            fail("backup_repository_verification_failed")
    return {"artifact": expected, "bytes": None, "verified": True}


def valid_excludes(values):
    if not isinstance(values, list) or len(values) > 64 or any(not isinstance(item, str) or not 0 < len(item) <= 256
            or any(ord(char) < 32 or ord(char) == 127 for char in item) for item in values):
        fail("invalid_backup_excludes")
    return values


class BackupSummary:
    def __init__(self):
        self.pending = bytearray()
        self.summary = None

    def feed(self, chunk):
        self.pending.extend(chunk)
        if len(self.pending) > 1024 * 1024:
            fail("backup_command_output_limit")
        while (newline := self.pending.find(b"\n")) >= 0:
            line = bytes(self.pending[:newline])
            del self.pending[:newline + 1]
            try:
                record = json.loads(line)
            except ValueError:
                fail("backup_output_invalid")
            if isinstance(record, dict) and record.get("message_type") == "summary":
                self.summary = record


def assert_source_tree(source, destination, mounts):
    if any(beneath(source, item) or beneath(item, source) for item in PROTECTED):
        fail("backup_source_protected")
    if beneath(destination, source) or beneath(source, destination):
        fail("backup_source_overlaps_destination")
    if any(isinstance(row.get("target"), str) and row["target"] != source and beneath(row["target"], source)
           for row in mounts):
        fail("backup_source_has_nested_mount")


def run_folder(job, progress):
    identifier = job.get("id")
    expected = job.get("repository_id")
    if not isinstance(identifier, str) or not NAME.fullmatch(identifier) or not isinstance(expected, str) or not HEX_ID.fullmatch(expected):
        fail("invalid_backup_configuration")
    source, target = job["source"], job["destination"]
    path_parts(source)
    path_parts(target)
    excludes = valid_excludes(job.get("excludes", []))
    progress("checking_destination")
    with open_path(source, missing_code="source_unavailable") as source_fd, repository(job, writable=True) as (argv, fds, destination):
        mounts = current_mounts()
        assert_source_tree(source, target, mounts)
        source_identity = identity(assert_identity(source_fd, job["source_identity"], mounts, mismatch_code="source_changed"))
        if source_identity["uuid"] == mount_identity_fd(destination)["uuid"]:
            fail("backup_same_filesystem")
        assert_same_path(source, source_fd)
        repo_id(argv, fds, expected)
        progress("backing_up")
        summary = BackupSummary()
        tag = "nexora-folder-" + identifier
        arguments = [*argv, "--json", "backup", "--one-file-system", "--exclude-caches", "--tag", tag,
                     "--group-by", "host,paths,tags", *(f"--exclude={value}" for value in excludes), "--", "."]
        status, _ = bounded(arguments, cwd=fd_path(source_fd), fds=(*fds, source_fd), timeout=43_200,
                            collect=False, receive=summary.feed)
        result = summary.summary or {}
        backup = result.get("snapshot_id")
        if status or not isinstance(backup, str) or not HEX_ID.fullmatch(backup):
            fail("backup_source_incomplete")
        assert_same_path(source, source_fd)
        assert_source_tree(source, target, current_mounts())
        stored = result.get("data_added_packed")
        measured = stored if type(stored) is int and stored >= 0 else None
        progress("verifying", measured)
        if bounded([*argv, "check"], fds=fds, timeout=7200, collect=False)[0]:
            fail("backup_repository_verification_failed")
        return {"artifact": backup, "bytes": measured,
                "verified": True, "warning": "Restic history is retained. Automatic forgetting and pruning are disabled."}
