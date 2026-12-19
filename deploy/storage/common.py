"""Fixed, local-only installer contract. No credentials or shell expansion."""
import subprocess

LABEL = "General_Storage"
TARGET = "/Storage/main"
SUBVOL = "main_pool"
OPTIONS = "rw,autodefrag,compress=zstd:3,noatime,space_cache=v2,subvol=main_pool"


class StorageError(RuntimeError):
    """Stop the storage stage without retrying a destructive operation."""


def run(*args: str) -> str:
    try:
        result = subprocess.run(args, stdin=subprocess.DEVNULL, capture_output=True,
                                text=True, errors="replace", check=False, env={
                                    "PATH": "/usr/bin:/usr/sbin", "LC_ALL": "C",
                                })
    except OSError as exc:
        raise StorageError(f"Cannot run {args[0]}: {exc}") from exc
    if result.returncode:
        message = (result.stderr or result.stdout).strip()[-1600:]
        raise StorageError(f"{args[0]} failed ({result.returncode}): {message!r}")
    return result.stdout
