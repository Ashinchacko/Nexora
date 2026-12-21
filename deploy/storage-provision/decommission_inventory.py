"""Read-only evidence used for Btrfs decommission review and admission."""

import hashlib
import json
import os
from pathlib import Path
import re
import selectors
import shlex
import stat
import subprocess
import time

from common import StorageError
from inventory import _unescape, discover
from maintenance import _anchored, _mounts, _parse_scrub, _target
from pool import _read_fstab, _uuid


ENV = {"LC_ALL": "C", "PATH": "/usr/bin:/usr/sbin"}
DEVICE = re.compile(r"/dev/(?:sd[a-z]+|hd[a-z]+|nvme[0-9]+n[0-9]+|vd[a-z]+|xvd[a-z]+|mmcblk[0-9]+)")
PROFILE = {"raid0": 1, "raid1": 2, "raid10": 3}
SAFE_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9 _.-]{0,63}")
JOB = re.compile(r"[a-z0-9][a-z0-9-]{0,31}")
KNOWN_USE = {"active Btrfs member", "configured in fstab", "mounted or active"}
MAX_EVIDENCE = 256 * 1024


def _require(condition, reason):
    if not condition:
        raise StorageError(reason)


def _text(value, limit=160):
    return "".join(c if c.isprintable() else "?" for c in str(value))[:limit]


def _capture(*args, descriptor=None, timeout=3):
    """Bound both the subprocess lifetime and its output before decoding."""
    deadline = time.monotonic() + timeout
    try:
        with subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, env=ENV,
                              pass_fds=() if descriptor is None else (descriptor,)) as child:
            try:
                data = bytearray()
                with selectors.DefaultSelector() as selector:
                    selector.register(child.stdout, selectors.EVENT_READ)
                    while True:
                        remaining = deadline - time.monotonic()
                        _require(remaining > 0 and selector.select(remaining),
                                 f"{args[0]} did not return storage evidence in time.")
                        chunk = os.read(child.stdout.fileno(), 16384)
                        if not chunk:
                            break
                        data.extend(chunk)
                        _require(len(data) <= MAX_EVIDENCE, "Storage evidence exceeds its safe review limit.")
                status = child.wait(timeout=max(0.01, deadline - time.monotonic()))
                _require(status == 0, f"{args[0]} could not verify the storage evidence.")
                return data.decode("utf-8", errors="strict")
            finally:
                if child.poll() is None:
                    child.kill()
    except (OSError, UnicodeError, subprocess.SubprocessError) as exc:
        raise StorageError(f"{args[0]} could not verify the storage evidence.") from exc


def _parse_members(raw, fsid):
    header = re.findall(r"^Label:\s*'([^']*)'\s+uuid:\s*(\S+)\s*$", raw, re.M)
    count = re.findall(r"Total devices\s+(\d+)", raw)
    rows = re.findall(r"^\s*devid\s+(\d+)\s+size\s+\d+\s+used\s+\d+\s+path\s+(\S+)\s*$", raw, re.M)
    _require(len(header) == 1 and header[0][1].lower() == fsid
             and SAFE_NAME.fullmatch(header[0][0]), "Btrfs label or filesystem UUID could not be verified.")
    _require(not re.search(r"^\s*\*\*\* Some devices missing", raw, re.M | re.I)
             and len(count) == 1 and int(count[0]) == len(rows)
             and 1 <= len(rows) <= 16 and len({row[0] for row in rows}) == len(rows),
             "The array has missing members or ambiguous device information.")
    paths = [os.path.realpath(path) for _, path in rows]
    _require(all(DEVICE.fullmatch(path) for path in paths) and len(set(paths)) == len(paths),
             "The array must use distinct supported whole drives.")
    return header[0][0], sorted(paths)


def _parse_usage(raw):
    allocated = re.findall(r"^\s*(Data|Metadata),\s*([^:]+):", raw, re.M | re.I)
    profiles = {(kind.lower(), level.strip().lower()) for kind, level in allocated}
    if any(profiles == {("data", "single"), ("metadata", meta)} for meta in ("dup", "single")):
        profile = "single"
    else:
        profile = next((p for p in PROFILE if profiles == {("data", p), ("metadata", p)}), None)
    missing = re.findall(r"^\s*Device missing:\s*(\d+)\s*$", raw, re.M)
    total = re.findall(r"^\s*Device size:\s*(\d+)\s*$", raw, re.M)
    used = re.findall(r"^\s*Used:\s*(\d+)\s*$", raw, re.M)
    _require(profile is not None and len(allocated) == 2,
             "Removal requires standalone Btrfs or matching Btrfs RAID 0, RAID 1, or RAID 10 profiles.")
    _require(missing == ["0"] and len(total) == 1 and len(used) == 1
             and 0 <= int(used[0]) <= int(total[0]), "Btrfs capacity or missing members could not be verified.")
    return profile, int(total[0]), int(used[0])


def _member_uuid(path, fsid):
    fields = {}
    for line in _capture("blkid", "-p", "-o", "export", "--", path).splitlines():
        key, equal, value = line.partition("=")
        _require(equal and key not in fields, "A member signature is ambiguous.")
        fields[key] = value
    _require(fields.get("TYPE") == "btrfs" and fields.get("UUID", "").lower() == fsid,
             "A device no longer has the expected Btrfs filesystem signature.")
    return _uuid(fields.get("UUID_SUB"))


def _member(disk, fsid, target_paths):
    path, number, sequence, identity, nodes = disk.identity
    allowed = KNOWN_USE | {f"configured in fstab: {target}" for target in target_paths}
    _require(path == disk.path and DEVICE.fullmatch(path) and disk.serial != "Unavailable"
             and bool(disk.serial.strip()) and bool(identity.strip()) and sequence.isdecimal()
             and int(sequence) > 0 and bool(re.fullmatch(r"\d+:\d+", number)),
             "A member lacks a stable drive identifier or serial number.")
    unexpected = sorted(set(disk.reasons) - allowed)
    locations = set(disk.mounts) - set(target_paths)
    _require(not unexpected and not locations,
             f"{_text(path)} is protected or in use: {_text(', '.join(unexpected or sorted(locations)))}.")
    _require(len(nodes) == 1 and nodes[0][0] == Path(path).name,
             f"{_text(path)} contains potentially unrelated partitions or devices.")
    _, metadata, edges, probes = nodes[0]
    metadata = dict(metadata)
    _require(not any(value for _, value in edges) and metadata.get("fstype") == "btrfs"
             and metadata.get("uuid", "").lower() == fsid
             and bool(probes) and all(probe[0] == "btrfs" and probe[2].lower() == fsid for probe in probes),
             f"{_text(path)} contains an unrelated signature or dependency.")
    return {"path": path, "model": _text(disk.model), "serial": _text(disk.serial),
            "stable_id": identity, "dev_t": number, "diskseq": sequence,
            "member_uuid": _member_uuid(path, fsid), "size_bytes": disk.size}


def _inside(value, roots):
    return any(value == root or value.startswith(root + "/") for root in roots)


def _read(path, maximum=MAX_EVIDENCE, *, filesystem_names=False):
    with path.open("rb") as stream:
        data = stream.read(maximum + 1)
    _require(len(data) <= maximum, "Storage dependency information exceeds its review limit.")
    return os.fsdecode(data) if filesystem_names else data.decode("utf-8", errors="strict")


def _root_file(path, *, private=False):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as stream:
        info = os.fstat(stream.fileno())
        _require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_nlink == 1
                 and not info.st_mode & (0o077 if private else 0o022),
                 "A root-owned storage dependency record could not be trusted.")
        body = stream.read(MAX_EVIDENCE + 1)
    _require(len(body) <= MAX_EVIDENCE, "A storage dependency record exceeds its safe review limit.")
    return body.decode("utf-8", errors="strict")


def _mountinfo(path):
    mounts = []
    for line in _read(path, 2 * 1024 * 1024, filesystem_names=True).rstrip("\n").split("\n"):
        before, after = line.split(" - ", 1)
        fields = before.split(" ")
        fs, source, options = after.split(" ", 2)
        propagation = {name: value for name, _, value in
                       (item.partition(":") for item in fields[6:]) if name in {"shared", "master"}}
        mounts.append({"id": int(fields[0]), "dev_t": fields[2], "root": _unescape(fields[3]),
                       "target": _unescape(fields[4]), "source": _unescape(source),
                       "filesystem": fs, "options": _unescape(options), **propagation})
    return mounts


def _host_mounts(fsid):
    expected = {int(row["id"]): row["target"] for row in _mounts()
                if (row.get("uuid") or "").lower() == fsid}
    rows = _mountinfo(Path("/proc/self/mountinfo"))
    records = [row for row in rows if row["id"] in expected]
    _require(expected and len(records) == len(expected)
             and all(row["filesystem"] == "btrfs" and row["target"] == expected[row["id"]] for row in records),
             "Live Btrfs mounts could not be bound to the selected UUID.")
    direct = [row["target"] for row in records if Path(row["target"]).parent == Path("/Storage")]
    _require(len(direct) == 1, "Deletion requires one unambiguous storage mount directly under /Storage.")
    primary = str(_target(direct[0]))
    _require(all(_inside(row["target"], (primary,)) and str(Path(row["target"])) == row["target"]
                 and all(part not in (".", "..") for part in row["target"].split("/"))
                 and not any(not c.isprintable() for c in row["target"]) for row in records)
             and len({row["target"] for row in records}) == len(records),
             "Another Btrfs mount lies outside the selected storage tree or overlaps it.")
    _require(not any(_inside(row["target"], (primary,)) and row["id"] not in expected for row in rows),
             "An unrelated filesystem is mounted inside the selected storage tree.")
    _require(not any("degraded" in row["options"].split(",") for row in records),
             "The selected array is mounted degraded.")
    return primary, sorted(records, key=lambda row: row["target"])


def _systemd_mount_dependencies(records):
    # Active mountpoint aliases and nested mounts have already been checked by
    # _host_mounts. Native units or automounts could reattach the FS after an
    # unmount, so only generated fstab units are eligible for routine deletion.
    for row in records:
        mount = _capture("systemd-escape", "--path", "--suffix=mount", row["target"]).strip()
        _require(re.fullmatch(r"[A-Za-z0-9_.@\\-]+\.mount", mount),
                 "Could not verify the systemd mount identity.")
        for kind in ("mount", "automount"):
            unit = mount.removesuffix(".mount") + "." + kind
            output = _capture("systemctl", "show", "--property=LoadState,FragmentPath,SourcePath,DropInPaths", unit)
            values = dict(line.split("=", 1) for line in output.splitlines() if "=" in line)
            if values.get("LoadState") == "not-found" and not values.get("DropInPaths"):
                continue
            generated = (values.get("LoadState") == "loaded"
                         and values.get("SourcePath") == "/etc/fstab"
                         and values.get("FragmentPath", "").startswith(("/run/systemd/generator/",
                                                                       "/run/systemd/generator.late/"))
                         and not values.get("DropInPaths"))
            _require(kind == "mount" and generated,
                     "A custom mount unit, automount, or drop-in must be retired before deletion.")


def _persistent_mounts(fsid, label, members, mounts):
    data, _ = _read_fstab()
    roots = [row["target"] for row in mounts]
    paths = {m["path"] for m in members}
    owned = set()
    for number, line in enumerate(data.decode(errors="surrogateescape").splitlines()):
        parts = line.partition("#")[0].split()
        if len(parts) < 3:
            continue
        source, target, kind = (_unescape(value) for value in parts[:3])
        direct = source.lower() == f"uuid={fsid}"
        by_device = source.startswith("/dev/") and os.path.realpath(source) in paths
        by_label = source == f"LABEL={label}"
        by_path = source.startswith("/") and _inside(os.path.realpath(source), roots)
        overlap = _inside(target, roots)
        if direct or by_device or by_label or by_path or overlap:
            _require(direct and kind == "btrfs" and target in roots and target not in owned,
                     "An ambiguous or dependent fstab entry must be resolved before deletion.")
            owned.add(target)
    return hashlib.sha256(data).hexdigest(), sorted(owned)


def _link_targets(paths):
    return "(?:" + "|".join(re.escape(path) for path in paths) + r")(?=/|$|[\s,;:\x22\x27])"


def _consumer_inventory(review, *, allow_propagated=False, proc=Path("/proc")):
    """Inspect open resources and distinct kernel mount namespaces, without reading user data."""
    mount_records = review["mount_records"]
    roots = [review["mount"]]
    device_nodes = {member["path"] for member in review["members"]}
    paths = roots + sorted(device_nodes)
    mount_devices = {row["dev_t"] for row in mount_records}
    block_devices = {member["dev_t"] for member in review["members"]}
    all_devices = mount_devices | block_devices
    own_namespace = (proc / "self/ns/mnt").stat().st_ino
    namespaces = {own_namespace}
    source_refs = re.compile(_link_targets(paths))
    source_uuid = {f"UUID={review['uuid']}".casefold(), f"/dev/disk/by-uuid/{review['uuid']}".casefold()}
    host_mounts = {row["target"]: row for row in mount_records}

    def matches(row):
        source = row["source"]
        return (row["dev_t"] in all_devices or source.casefold() in source_uuid
                or (source.startswith("/dev/") and os.path.realpath(source) in device_nodes)
                or source_refs.search(row["root"] + " " + row["options"]))

    def inherited(row):
        if not allow_propagated:
            return False
        host = host_mounts.get(row["target"])
        return (host is not None and host.get("shared") is not None
                and host["shared"] in (row.get("master"), row.get("shared"))
                and row["dev_t"] == host["dev_t"] and row["root"] == host["root"]
                and row["filesystem"] == host["filesystem"])

    deadline = time.monotonic() + 8
    deps = []
    tasks = [entry for entry in proc.iterdir() if entry.name.isdecimal()]
    _require(len(tasks) <= 8192, "Too many processes to verify filesystem use safely.")
    self_task = str(os.getpid())
    for task in tasks:
        if task.name == self_task:
            continue
        _require(time.monotonic() < deadline, "Could not verify all mount and process dependencies in time.")
        try:
            namespace = (task / "ns/mnt").stat().st_ino
        except FileNotFoundError:
            # Kernel threads have no file descriptors or addresses in a user mount namespace.
            continue
        except PermissionError as exc:
            raise StorageError("A process mount namespace could not be inspected.") from exc
        try:
            name = _text(_read(task / "comm", 1024, filesystem_names=True).strip(), 40)
            if namespace not in namespaces:
                rows = _mountinfo(task / "mountinfo")
                namespaces.add(namespace)
                if any(matches(row) and not inherited(row) for row in rows):
                    deps.append(f"Mount namespace held by {name} (PID {task.name})")
            fds = []
            with os.scandir(task / "fd") as entries:
                for entry in entries:
                    _require(len(fds) < 4096 and time.monotonic() < deadline,
                             "A process has too many open files to verify storage use safely.")
                    fds.append(Path(entry.path))
            used = False
            for entry in [task / "cwd", task / "root", task / "exe", *fds]:
                try:
                    info = entry.stat()
                    linked = os.readlink(entry)
                except (FileNotFoundError, ProcessLookupError):
                    continue
                number = info.st_rdev if stat.S_ISBLK(info.st_mode) else info.st_dev
                if (f"{os.major(number)}:{os.minor(number)}" in all_devices
                        or _inside(linked.removesuffix(" (deleted)"), roots)):
                    used = True
                    break
            if not used:
                for line in _read(task / "maps", 2 * 1024 * 1024, filesystem_names=True).split("\n"):
                    fields = line.split(maxsplit=5)
                    if len(fields) >= 5 and fields[4] != "0":
                        major, minor = (int(part, 16) for part in fields[3].split(":"))
                        if (f"{major}:{minor}" in all_devices
                                or len(fields) == 6 and _inside(_unescape(fields[5]).removesuffix(" (deleted)"), roots)):
                            used = True
                            break
            if used:
                kind = "SSH transfer or session" if any(tag in name for tag in ("sftp", "sshd")) else "Process"
                deps.append(f"{kind}: {name} (PID {task.name})")
        except (FileNotFoundError, ProcessLookupError):
            # Exited during the scan. A final scan and a regular unmount catch new activity.
            continue
        except (OSError, ValueError, UnicodeError) as exc:
            # Record the failed evidence class without paths, command lines, or mapped file names.
            detail = f"errno {exc.errno}" if isinstance(exc, OSError) else type(exc).__name__
            raise StorageError(f"Could not verify storage use by a process (PID {task.name}, {detail}).") from exc
    return sorted(set(deps))


def _backup_inventory(fsid, roots):
    path = Path("/etc/nexora/backup-jobs.json")
    try:
        raw = json.loads(_root_file(path, private=True))
    except FileNotFoundError:
        return [], [], []
    _require(isinstance(raw, dict) and raw.get("version") == 1
             and isinstance(raw.get("jobs"), list) and len(raw["jobs"]) <= 24,
             "The backup policy could not be verified.")
    deps, blockers, local_jobs = [], [], []
    for job in raw["jobs"]:
        _require(isinstance(job, dict) and isinstance(job.get("id"), str) and JOB.fullmatch(job["id"])
                 and job.get("kind") in ("snapshot", "btrfs", "folder"),
                 "The backup policy contains an unrecognized job.")
        using = []
        for side in ("source", "destination"):
            identity, value = job.get(side + "_identity"), job.get(side)
            _require(isinstance(identity, dict) and isinstance(identity.get("uuid"), str)
                     and isinstance(value, str) and value.startswith("/"),
                     "A backup source or repository identity could not be verified.")
            using.append(identity["uuid"].lower() == fsid or _inside(os.path.realpath(value), roots))
        if not any(using):
            continue
        deps.append(f"Backup job {job['id']} ({job['kind']})")
        if (job["kind"] == "snapshot" and all(using) and job["source"] == job["destination"]
                and _inside(os.path.realpath(job["source"]), roots)
                and job["source_identity"]["uuid"].lower() == job["destination_identity"]["uuid"].lower() == fsid):
            local_jobs.append(job)
        else:
            blockers.append(f"Resolve backup job or repository {job['id']} before deletion.")
    return deps, blockers, local_jobs


def _snapshot_inventory(roots, mount_devices):
    directory = Path("/etc/snapper/configs")
    try:
        paths = sorted(directory.iterdir())
    except FileNotFoundError:
        return [], []
    _require(len(paths) <= 128, "Too many Snapper configurations to verify safely.")
    names, blockers = [], []
    for path in paths:
        _require(re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_-]{0,63}", path.name),
                 "A Snapper configuration could not be identified.")
        fields = {}
        for line in _root_file(path).splitlines():
            key, sep, value = line.partition("=")
            key = key.strip()
            if sep and key in ("SUBVOLUME", "FSTYPE"):
                parsed = shlex.split(value, comments=True, posix=True)
                _require(len(parsed) == 1 and key not in fields, "A Snapper config uses an ambiguous subvolume.")
                fields[key] = parsed[0]
        _require(fields.get("SUBVOLUME", "").startswith("/"),
                 "A Snapper configuration has no verifiable subvolume.")
        target = os.path.realpath(fields["SUBVOLUME"])
        if not _inside(target, roots):
            continue
        current = os.stat(target).st_dev
        if fields.get("FSTYPE") == "btrfs" and f"{os.major(current)}:{os.minor(current)}" in mount_devices:
            names.append(path.name)
        else:
            blockers.append(f"Snapper configuration {path.name} could not be bound to this array.")
    return names, blockers


def _definition_text(resolved, allowed_roots):
    _require(_inside(str(resolved), [str(root) for root in allowed_roots]),
             "A container or service definition leads outside its configuration directories.")
    # Use directory descriptors for the canonical path, so a changed parent
    # link cannot make the privileged scan read an unrelated file.
    directory_flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC
    directory = os.open("/", directory_flags)
    try:
        for component in resolved.parts[1:-1]:
            child = os.open(component, directory_flags, dir_fd=directory)
            os.close(directory)
            directory = child
        fd = os.open(resolved.name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC, dir_fd=directory)
        with os.fdopen(fd, "rb") as stream:
            if not stat.S_ISREG(os.fstat(stream.fileno()).st_mode):
                return ""
            data = stream.read(MAX_EVIDENCE + 1)
    finally:
        os.close(directory)
    _require(len(data) <= MAX_EVIDENCE, "A container or service definition exceeds its safe review limit.")
    return data.decode("utf-8", errors="strict")


def _dependency_files(roots):
    """Check declared Podman storage and Quadlet paths without invoking the runtime."""
    homes = []
    for line in _read(Path("/etc/passwd")).splitlines():
        fields = line.split(":")
        _require(len(fields) == 7 and fields[2].isdigit(), "Linux account storage could not be verified.")
        if int(fields[2]) == 0 or 1000 <= int(fields[2]) < 65534:
            home = Path(fields[5])
            _require(home.is_absolute(), "An account has an unsupported home directory.")
            homes.append(home)
    _require(len(homes) <= 128, "Too many user Podman configurations to verify safely.")
    matches = re.compile(_link_targets(roots))
    deps = []
    config_dirs = [Path("/etc/containers"), Path("/usr/share/containers"),
                   *(home / ".config/containers" for home in homes)]
    unit_dirs = [Path("/etc/systemd/system"), Path("/etc/systemd/user"),
                 *(home / ".config/systemd/user" for home in homes)]
    system_roots = tuple(Path(path) for path in ("/etc/containers", "/usr/share/containers", "/etc/systemd/system",
                        "/etc/systemd/user", "/usr/lib/systemd/system", "/usr/lib/systemd/user"))
    candidates = {path / name: path for path in config_dirs for name in ("storage.conf", "containers.conf")}
    examined = 0
    deadline = time.monotonic() + 4
    for directory in [*(p / "systemd" for p in config_dirs), *unit_dirs]:
        for item in directory.glob("**/*"):
            examined += 1
            _require(examined <= 4096 and time.monotonic() < deadline,
                     "Too many container or service definitions to verify safely.")
            if item.suffix in {".container", ".volume", ".kube", ".pod", ".service", ".conf"}:
                candidates[item] = directory
    for path, directory in sorted(candidates.items()):
        try:
            resolved = path.resolve(strict=True)
        except (FileNotFoundError, NotADirectoryError):
            continue
        if _inside(str(resolved), roots):
            deps.append(f"Application configuration stored on the array: {_text(path.name, 96)}")
            continue
        if resolved == Path("/dev/null"):
            continue  # systemd's explicit mask
        _require(time.monotonic() < deadline, "Application dependencies could not be verified in time.")
        definition = _definition_text(resolved, (*system_roots, directory))
        # A definition can contain credentials. Only report the matching filename.
        if matches.search(definition):
            deps.append(f"Podman or service definition uses the array: {_text(path.name, 96)}")
    return sorted(set(deps))


def _subvolumes(raw):
    rows = {}
    for line in raw.splitlines():
        item = re.fullmatch(r"ID (\d+) gen \d+ top level \d+ path (.+)", line)
        _require(item is not None and len(rows) < 4096 and item[1] not in rows
                 and len(item[2]) <= 1024 and item[2].isprintable(),
                 "The array subvolume inventory could not be verified.")
        rows[item[1]] = item[2]
    return rows


def inspect_array(fsid, *, delete_standalone=False):
    """Return a fresh immutable identity proof and currently observed dependencies."""
    fsid = _uuid(fsid)
    mount, records = _host_mounts(fsid)
    mounts = [row["target"] for row in records]
    with _anchored(fsid, Path(mount)) as (fd, anchor):
        label, paths = _parse_members(_capture("btrfs", "filesystem", "show", "--raw", anchor, descriptor=fd), fsid)
        profile, _, _ = _parse_usage(_capture("btrfs", "filesystem", "usage", "--raw", anchor, descriptor=fd))
        valid_members = len(paths) == 1 if profile == "single" else len(paths) >= PROFILE[profile]
        _require(valid_members, "Installed members do not match the Btrfs profile.")
        known = {disk.path: disk for disk in discover(reserved_label=None)}
        _require(set(paths) <= set(known), "An array member is unavailable in the protected disk inventory.")
        members = [_member(known[path], fsid, mounts) for path in paths]
        _require(len({entry["member_uuid"] for entry in members}) == len(members),
                 "Btrfs member identities are duplicated.")
        capacity = os.fstatvfs(fd)
        total_bytes = capacity.f_frsize * capacity.f_blocks
        used_bytes = capacity.f_frsize * (capacity.f_blocks - capacity.f_bfree)
        _require(0 <= used_bytes <= total_bytes and total_bytes > 0, "Array capacity could not be verified.")
        subvolumes = _subvolumes(_capture("btrfs", "subvolume", "list", "-a", anchor, descriptor=fd))
        snapshots = _subvolumes(_capture("btrfs", "subvolume", "list", "-a", "-s", anchor, descriptor=fd))
        _require(set(snapshots) <= set(subvolumes), "Snapshot membership changed during review.")
        scrub = _parse_scrub(_capture("btrfs", "scrub", "status", anchor, descriptor=fd))[0]
        balance = _capture("btrfs", "balance", "status", anchor, descriptor=fd)
        if Path(f"/proc/self/fd/{fd}/NexoraBackups").exists():
            repository = "A backup repository exists on the array."
        else:
            repository = None

    fstab_digest, fstab_mounts = _persistent_mounts(fsid, label, members, records)
    _systemd_mount_dependencies(records)
    proof = {"uuid": fsid, "name": label, "profile": profile, "mount": mount, "mounts": mounts,
             "members": members, "mount_records": records, "fstab_digest": fstab_digest,
             "fstab_mounts": fstab_mounts, "subvolumes": subvolumes, "snapshots": snapshots}
    deps, blockers, jobs = _backup_inventory(fsid, mounts)
    configs, config_blockers = _snapshot_inventory(mounts, {r["dev_t"] for r in records})
    blockers.extend(config_blockers)
    if profile == "single" and not delete_standalone:
        blockers.extend(f"Resolve backup job {job['id']} before removal." for job in jobs)
        blockers.extend(f"Resolve Snapper configuration {name} before removal." for name in configs)
    deps.extend(f"Snapper configuration {name}" for name in configs)
    deps.extend(in_use := _consumer_inventory(proof, allow_propagated=True))
    blockers.extend(in_use)
    deps.extend(applications := _dependency_files(mounts))
    blockers.extend(applications)
    if repository is not None:
        blockers.append(repository)
    if scrub == "running" or not balance.startswith("No balance found"):
        blockers.append("Btrfs maintenance is active or could not be ruled out.")
    proof.update(snapshot_configs=configs, backup_jobs=jobs, dependencies=sorted(set(deps)),
                 blockers=sorted(set(blockers)))
    review_id = hashlib.sha256(json.dumps(proof, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    proof.update(review_id=review_id, total_bytes=total_bytes, used_bytes=used_bytes,
                 snapshot_count=len(snapshots), subvolume_count=len(subvolumes))
    return proof


def review_arrays():
    """Bound the report and expose a reason for a missing or unsupported member."""
    found = set()
    rows = []
    deadline = time.monotonic() + 12
    for row in _mounts():
        if time.monotonic() >= deadline or len(rows) >= 8:
            break
        try:
            path = _target(row.get("target"))
        except StorageError:
            continue
        try:
            fsid = _uuid(row.get("uuid"))
        except StorageError:
            continue
        if fsid in found:
            continue
        found.add(fsid)
        try:
            current = inspect_array(fsid)
            public = {key: current[key] for key in ("uuid", "name", "profile", "mount", "mounts",
                      "total_bytes", "used_bytes", "subvolume_count", "snapshot_count",
                      "dependencies", "blockers", "review_id", "fstab_mounts")}
            public["members"] = [{key: member[key] for key in ("path", "model", "serial", "size_bytes")}
                                 for member in current["members"]]
        except (StorageError, OSError, ValueError, TypeError, LookupError) as exc:
            public = {"uuid": fsid, "name": path.name, "mount": str(path),
                      "mounts": [str(path)], "members": [], "dependencies": [],
                      "blockers": [_text(exc, 200)]}
        rows.append(public)
    return rows


def verify_unmounted_members(review, remaining=None):
    """Revalidate immediately before every irreversible write and after the final write."""
    if remaining is None:
        remaining = review["members"]
    fsid = _uuid(review["uuid"])
    _require(not any((row.get("uuid") or "").lower() == fsid for row in _mounts()),
             "The selected array is still mounted or has remounted.")
    rows = _mountinfo(Path("/proc/self/mountinfo"))
    protected_target = review["mount"]
    member_paths = {member["path"] for member in review["members"]}
    _require(not any(_inside(row["target"], (protected_target,)) or row["source"] in member_paths for row in rows),
             "A mount still uses the selected storage path or one of its drives.")
    _require(not _consumer_inventory(review), "A process or another mount namespace still depends on the array.")
    known = {disk.path: disk for disk in discover(reserved_label=None)}
    for member in review["members"]:
        disk = known.get(member["path"])
        _require(disk is not None and disk.identity[:4] == (member["path"], member["dev_t"],
                 member["diskseq"], member["stable_id"]) and disk.serial == member["serial"]
                 and disk.size == member["size_bytes"] and not disk.mounts,
                 "An authorized member is missing, mounted or has changed identity.")
        _require(not (set(disk.reasons) - KNOWN_USE - {f"configured in fstab: {p}" for p in review["mounts"]}),
                 f"{_text(member['path'])} became protected or is in use.")
    for member in remaining:
        _require(member in review["members"] and _member(known[member["path"]], fsid, review["mounts"]) == member,
                 "The member's filesystem signatures or identity changed after approval.")
