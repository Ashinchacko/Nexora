"""Small shared primitives for the rootless Immich worker."""
import contextlib
import fcntl
import json
import os
from pathlib import Path
import re
import signal
import stat
import subprocess
import tempfile


class Blocked(Exception):
    """Only fixed, user-safe messages from this class may reach the client."""


class WorkerInterrupted(BaseException):
    """Stop the active command before the cancellation worker changes resources."""


class CommandFailure(Blocked):
    def __init__(self, command, *, status=None, timeout=None, detail="", message=None):
        self.command = command
        self.status = status
        self.timeout = timeout
        self.detail = detail
        outcome = (f"exit status {status}" if status is not None else
                   f"timed out after {timeout} seconds" if timeout is not None else "could not launch")
        self.diagnostic = f"{command}: {outcome}" + (f" · {detail}" if detail else "")
        super().__init__(message or f"{command} {outcome}.")


def safe_diagnostic(data):
    """Only expose known operational error signatures, never arbitrary log text."""
    signatures = (
        "permission denied", "read-only file system", "no space left on device",
        "address already in use", "connection refused", "accepting connections",
        "database system is ready to accept connections", "nil pointer evaluating",
        "no such file or directory", "operation not permitted", "context deadline exceeded",
        "unable to start container", "container is not running", "cannot assign requested address",
        "network is unreachable", "manifest unknown", "unauthorized", "too many requests",
        "was already loaded or has a fragment file",
    )
    lines = data.decode("utf-8", errors="replace").lower() if isinstance(data, bytes) else data.lower()
    lines = re.sub(r"\x1b\[[0-9;]*m", "", lines)
    return ", ".join(signature for signature in signatures if signature in lines)


def require(condition, message):
    if not condition:
        raise Blocked(message)


def run(*args, timeout=10, cwd=None, output=subprocess.PIPE, include_stderr=False):
    command = Path(args[0]).name
    with tempfile.TemporaryFile() as errors:
        def diagnostic():
            errors.seek(max(0, errors.tell() - 8192))
            return safe_diagnostic(errors.read(8192))

        try:
            proc = subprocess.Popen(args, cwd=cwd, stdin=subprocess.DEVNULL, stdout=output,
                                    stderr=subprocess.STDOUT if include_stderr else errors, start_new_session=True)
        except OSError:
            raise CommandFailure(command) from None
        try:
            stdout, _ = proc.communicate(timeout=timeout)
        except (subprocess.TimeoutExpired, WorkerInterrupted) as exc:
            # Terminate the command and its attached children. Podman starts
            # container monitors and port forwarders as detached processes.
            with contextlib.suppress(ProcessLookupError):
                os.killpg(proc.pid, signal.SIGTERM)
            try:
                proc.communicate(timeout=3)
            except subprocess.TimeoutExpired:
                with contextlib.suppress(ProcessLookupError):
                    os.killpg(proc.pid, signal.SIGKILL)
                proc.wait()
            if isinstance(exc, WorkerInterrupted):
                raise
            raise CommandFailure(command, timeout=timeout, detail=diagnostic()) from None
        if proc.returncode:
            raise CommandFailure(command, status=proc.returncode, detail=diagnostic())
    return (stdout or b"").decode().strip()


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
