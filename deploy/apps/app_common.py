"""Small shared primitives for the rootless Immich worker."""
import contextlib
import fcntl
import json
import os
from pathlib import Path
import stat
import subprocess
import tempfile


class Blocked(Exception):
    """Only fixed, user-safe messages from this class may reach the client."""


def require(condition, message):
    if not condition:
        raise Blocked(message)


def run(*args, timeout=10, cwd=None, output=subprocess.PIPE):
    try:
        result = subprocess.run(args, cwd=cwd, stdin=subprocess.DEVNULL, stdout=output,
                                stderr=subprocess.DEVNULL, timeout=timeout, check=True)
    except (OSError, subprocess.SubprocessError):
        raise Blocked(f"{Path(args[0]).name} failed or timed out. Check the host configuration.") from None
    return (result.stdout or b"").decode().strip()


def private_dir(path):
    require(path.resolve() == path, "Remove symbolic links from the deployment directory path.")
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    info = path.lstat()
    require(path.resolve(strict=True) == path and stat.S_ISDIR(info.st_mode)
            and info.st_uid == os.getuid() and not info.st_mode & 0o077,
            "Use an owner-only directory without symbolic links.")


def read_file(path, *, root=False):
    with os.fdopen(os.open(path, os.O_NOFOLLOW | os.O_NONBLOCK | os.O_RDONLY), "rb") as source:
        info = os.fstat(source.fileno())
        require(stat.S_ISREG(info.st_mode) and info.st_uid == (0 if root else os.getuid())
                and not info.st_mode & (0o022 if root else 0o077) and info.st_size <= 131072,
                "Unsafe file ownership, type, size or permissions.")
        return source.read(131073)


def atomic_write(path, data):
    fd, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, "w") as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(name, path)
        directory = os.open(path.parent, os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        Path(name).unlink(missing_ok=True)


def save(path, data):
    atomic_write(path, json.dumps(data, separators=(",", ":"), allow_nan=False))


@contextlib.contextmanager
def lock(path, *, system=False, wait=False):
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
    with os.fdopen(os.open(path, flags if system else flags | os.O_CREAT, 0o600), "rb") as handle:
        info = os.fstat(handle.fileno())
        require(stat.S_ISREG(info.st_mode) and info.st_uid == (0 if system else os.getuid())
                and not info.st_mode & 0o022, "Unsafe operation lock.")
        try:
            fcntl.flock(handle, fcntl.LOCK_EX | (0 if wait else fcntl.LOCK_NB))
        except BlockingIOError:
            raise Blocked("Another maintenance operation is running. Try again later.") from None
        yield
