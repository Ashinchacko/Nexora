"""Publish only completed, private pg_dump archives. Never copy a live data directory."""
from datetime import datetime, timezone
import gzip
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tempfile
from zoneinfo import ZoneInfo

from app_common import Blocked, require
from app_runtime import PODMAN


def prune(directory, job):
    config = job["config"]
    zone = ZoneInfo(config["timezone"])
    files = []
    for path in directory.iterdir():
        match = re.fullmatch(r"immich-" + job["jobId"] + r"-(\d{8}T\d{12}Z)\.sql\.gz", path.name)
        if not match:
            continue
        info = path.lstat()
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                or info.st_nlink != 1 or info.st_mode & 0o077):
            continue
        try:
            date = datetime.strptime(match[1], "%Y%m%dT%H%M%S%fZ").replace(tzinfo=timezone.utc)
        except ValueError:
            continue
        files.append((date, path))
    keep = set()
    for key, pattern in (("retention", "%Y%m%d"), ("weeklyRetention", "%G%V"),
                         ("monthlyRetention", "%Y%m")):
        periods = set()
        for date, path in sorted(files, reverse=True):
            bucket = date.astimezone(zone).strftime(pattern)
            if len(periods) < config[key] and bucket not in periods:
                periods.add(bucket)
                keep.add(path)
    for _, path in files:
        if path not in keep:
            path.unlink()


def dump(directory, job, database_id):
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    target = directory / f"immich-{job['jobId']}-{stamp}.sql.gz"
    command = (PODMAN, "exec", "--user", "postgres", database_id, "pg_dump", "--no-password",
               "--clean", "--if-exists", "--username=postgres", "--dbname=immich")
    fd, name = tempfile.mkstemp(dir=directory, prefix=".dump-")
    try:
        with os.fdopen(fd, "wb") as output, tempfile.TemporaryFile(dir=directory) as raw:
            try:
                subprocess.run(command, stdin=subprocess.DEVNULL, stdout=raw, stderr=subprocess.DEVNULL,
                               timeout=3600, check=True)
            except (OSError, subprocess.SubprocessError):
                raise Blocked("Database dump failed. Earlier backups were retained.") from None
            require(raw.tell() > 0, "Database dump was empty. Earlier backups were retained.")
            raw.seek(0)
            with gzip.GzipFile(fileobj=output, mode="wb") as compressed:
                shutil.copyfileobj(raw, compressed)
            output.flush()
            os.fsync(output.fileno())
        os.link(name, target)
        folder = os.open(directory, os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(folder)
        finally:
            os.close(folder)
    finally:
        Path(name).unlink(missing_ok=True)
    prune(directory, job)
