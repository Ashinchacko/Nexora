"""Scheduled local Snapper snapshots for a verified, existing configuration."""

import csv
import datetime as dt
import io
import json
from pathlib import Path
import re
import subprocess
from replication import mounted, opened_mount, snapshot_details, source_snapshot


class SnapshotUnavailable(Exception):
    error_code = "configuration_invalid"


def execute(*argv):
    result = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                            stdin=subprocess.DEVNULL, text=True, timeout=90, check=False)
    if result.returncode or len(result.stdout) > 1024 * 1024:
        raise SnapshotUnavailable()
    return result.stdout


def rows(*argv):
    return list(csv.DictReader(io.StringIO(execute(*argv)), strict=True))


def config_for(job):
    source = job["source"]
    if str(Path(source).resolve(strict=True)) != source:
        raise SnapshotUnavailable()
    mount = json.loads(execute("/usr/bin/findmnt", "--json", "--mountpoint", source,
                               "--output", "TARGET,UUID,FSTYPE,FSROOT,OPTIONS"))
    records = mount["filesystems"]
    if len(records) != 1:
        raise SnapshotUnavailable()
    mounted = records[0]
    if (mounted.get("target") != source or mounted.get("fstype") != "btrfs"
            or "rw" not in (mounted.get("options") or "").split(",")
            or any(mounted.get(field) != job["source_identity"].get(field) for field in ("uuid", "fstype", "fsroot"))):
        raise SnapshotUnavailable()
    candidates = [item["config"] for item in rows(
        "/usr/bin/snapper", "--utc", "--csvout", "list-configs", "--columns", "config,subvolume"
    ) if item.get("subvolume") == source]
    if len(candidates) != 1 or not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_-]{0,63}", candidates[0]):
        raise SnapshotUnavailable()
    snapper = ["/usr/bin/snapper", "--utc", "--csvout", "--config", candidates[0]]
    settings = {item["key"]: item["value"] for item in rows(*snapper, "get-config", "--columns", "key,value")}
    if settings.get("SUBVOLUME") != source or settings.get("FSTYPE") != "btrfs" or settings.get("TIMELINE_CREATE") != "no":
        raise SnapshotUnavailable()
    return snapper


def retention_candidates(snapshots, tag, retention, current):
    candidates = {}
    for entry in snapshots:
        number = entry.get("number", "")
        if (not re.fullmatch(r"[1-9][0-9]{0,9}", number) or entry.get("type") != "single"
                or entry.get("cleanup") or entry.get("active") != "no" or entry.get("default") != "no"
                or tag not in (entry.get("userdata") or "").split(",")):
            continue
        try:
            created = dt.datetime.fromisoformat(entry["date"])
            if created.tzinfo is None:
                created = created.replace(tzinfo=dt.timezone.utc)
        except (KeyError, TypeError, ValueError):
            continue
        candidates[number] = created
    keep = {current}
    newest = sorted(candidates, key=lambda number: (candidates[number], int(number)), reverse=True)
    for key, pattern in (("hourly", "%Y%m%d%H"), ("daily", "%Y%m%d"), ("weekly", "%G%V"),
                         ("monthly", "%Y%m"), ("yearly", "%Y")):
        count = retention.get(key, 0)
        if type(count) is not int or not 0 <= count <= 200:
            raise SnapshotUnavailable()
        periods = set()
        for number in newest:
            period = candidates[number].strftime(pattern)
            if len(periods) >= count:
                break
            if period not in periods:
                periods.add(period)
                keep.add(number)
    if all(retention.get(key, 0) == 0 for key in ("hourly", "daily", "weekly", "monthly", "yearly")):
        return []
    return [number for number in newest if number not in keep]


def run_snapshot(job, progress):
    progress("checking_destination")
    with opened_mount(job["source"]) as source:
        return run_checked_snapshot(job, source, progress)


def run_checked_snapshot(job, source, progress):
    snapper = config_for(job)
    tag = "nexora_job=" + job["id"]
    progress("snapshotting")
    mounted(job["source"], source, job["source_identity"], "source")
    number = execute(*snapper, "create", "--print-number", "--read-only", "--userdata", tag,
                     "--description", "Nexora scheduled restore point").strip()
    if not re.fullmatch(r"[1-9][0-9]{0,9}", number):
        raise SnapshotUnavailable()
    progress("verifying")
    with source_snapshot(source, number, job["source_identity"], job["source"]) as snapshot:
        snapshot_details(snapshot)
    columns = "number,type,date,cleanup,userdata,active,default"
    listing = rows(*snapper, "list", "--columns", columns)
    found = next((item for item in listing if item.get("number") == number and item.get("type") == "single"
                  and tag in (item.get("userdata") or "").split(",")), None)
    if found is None:
        raise SnapshotUnavailable()
    warning = None
    try:
        removals = retention_candidates(listing, tag, job["retention"], number)
        if removals:
            progress("retention")
            for identifier in removals[:32]:
                mounted(job["source"], source, job["source_identity"], "source")
                mounts = execute("/usr/bin/findmnt", "-rn", "-o", "SOURCE,FSROOT")
                current = rows(*snapper, "list", "--columns", columns)
                if (f"/.snapshots/{identifier}/snapshot" not in mounts
                        and identifier in retention_candidates(current, tag, job["retention"], number)):
                    execute(*snapper, "delete", identifier)
    except (SnapshotUnavailable, OSError, subprocess.SubprocessError):
        warning = "Retention could not be applied."
    return {"artifact": number, "bytes": None, "verified": True, "warning": warning}
