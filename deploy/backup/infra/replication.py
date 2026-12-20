"""Replicate snapshots from administrator-enrolled mounts to a private LUKS Btrfs target."""

import contextlib
import csv
import ctypes
import io
import json
import os
import pathlib
import re
import selectors
import stat
import subprocess
import time
import uuid

BTRFS = "/usr/bin/btrfs"
SNAPPER = "/usr/bin/snapper"
FINDMNT = "/usr/bin/findmnt"
ENV = {"PATH": "/usr/bin", "LC_ALL": "C.UTF-8"}
UUID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
JOB_ID = re.compile(r"[a-z0-9][a-z0-9_-]{0,63}")
CONFIG = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_-]{0,63}")
NUMBER = re.compile(r"[1-9][0-9]{0,9}")
ARTIFACT = re.compile(r"snapshot-[0-9a-f]{32}")
DIRECTORY_FLAGS = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC


class ReplicationError(Exception):
    def __init__(self, code):
        self.code = code
        self.error_code = {
            "replication_destination_absent": "destination_absent",
            "replication_destination_changed": "destination_changed",
            "replication_source_absent": "source_unavailable",
            "replication_source_changed": "source_changed",
            "replication_destination_unavailable": "destination_unavailable",
            "replication_encrypted_destination_required": "unsupported",
            "replication_insufficient_space": "destination_full",
            "replication_invalid_destination": "configuration_invalid",
            "replication_invalid_identity": "configuration_invalid",
            "replication_snapper_configuration_required": "unsupported",
            "replication_received_uuid_mismatch": "verification_failed",
            "replication_no_verified_copy": "verification_failed",
            "replication_snapshot_identity_unavailable": "verification_failed",
            "replication_snapshot_is_writable": "verification_failed",
            "replication_manifest_scope_changed": "repository_changed",
        }.get(code, "operation_failed")
        super().__init__(code)


def command(args, *, cwd=None, fds=(), timeout=10):
    try:
        result = subprocess.run(args, cwd=cwd, pass_fds=fds, env=ENV, stdin=subprocess.DEVNULL,
                                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=timeout, check=False)
        if result.returncode or len(result.stdout) > 1024 * 1024:
            raise ReplicationError("replication_probe_failed")
        return result.stdout.decode("utf-8", "strict")
    except (OSError, UnicodeError, subprocess.TimeoutExpired) as error:
        raise ReplicationError("replication_probe_failed") from error


def procpath(fd, name=None):
    path = f"/proc/self/fd/{fd}"
    return f"{path}/{name}" if name is not None else path


def require_identity(identity):
    if (not isinstance(identity, dict) or identity.get("fstype") != "btrfs"
            or not UUID.fullmatch(str(identity.get("uuid", "")))
            or not isinstance(identity.get("fsroot"), str) or not identity["fsroot"].startswith("/")):
        raise ReplicationError("replication_invalid_identity")


def identity_at(path):
    result = json.loads(command([FINDMNT, "--json", "--mountpoint", path, "--output", "TARGET,FSTYPE,FSROOT,UUID"]))
    mounts = result.get("filesystems", [])
    if len(mounts) != 1 or mounts[0].get("target") != path:
        raise ReplicationError("replication_mount_unavailable")
    return {key: mounts[0].get(key) for key in ("fstype", "fsroot", "uuid")}


def mount_id(fd):
    for line in pathlib.Path(f"/proc/self/fdinfo/{fd}").read_text().splitlines():
        if line.startswith("mnt_id:"):
            return line.split()[-1]
    raise ReplicationError("replication_mount_unavailable")


def mounted(path, fd, expected, role):
    try:
        if identity_at(path) == expected:
            with opened_mount(path) as actual:
                if mount_id(fd) == mount_id(actual):
                    return
    except (OSError, ReplicationError, ValueError):
        pass
    raise ReplicationError(f"replication_{role}_changed")


@contextlib.contextmanager
def opened_mount(path):
    if not isinstance(path, str) or not path.startswith("/") or str(pathlib.PurePosixPath(path)) != path or \
            any(part == ".." for part in pathlib.PurePosixPath(path).parts) or any(ord(c) < 32 for c in path):
        raise ReplicationError("replication_invalid_mount")
    descriptor = os.open("/", DIRECTORY_FLAGS)
    try:
        for part in pathlib.PurePosixPath(path).parts[1:]:
            child = os.open(part, DIRECTORY_FLAGS, dir_fd=descriptor)
            os.close(descriptor)
            descriptor = child
            info = os.fstat(descriptor)
            if info.st_uid != 0 or info.st_mode & 0o022:
                raise ReplicationError("replication_untrusted_mount_path")
        yield descriptor
    finally:
        os.close(descriptor)


@contextlib.contextmanager
def trusted_child(parent, name, *, create=False, same_mount=True, private=False):
    if not name or "/" in name or name in {".", ".."}:
        raise ReplicationError("replication_invalid_directory")
    if create:
        try:
            os.mkdir(name, 0o700, dir_fd=parent)
        except FileExistsError:
            pass
    child = os.open(name, DIRECTORY_FLAGS, dir_fd=parent)
    try:
        info = os.fstat(child)
        if (same_mount and mount_id(parent) != mount_id(child)) or info.st_uid != 0 or info.st_mode & (0o077 if private else 0o022):
            raise ReplicationError("replication_untrusted_directory")
        yield child
    finally:
        os.close(child)


def destination_support(filesystem_uuid):
    """Conservatively accept one known LUKS dm-crypt device only."""
    if not UUID.fullmatch(str(filesystem_uuid)):
        return False
    try:
        devices = list(pathlib.Path(f"/sys/fs/btrfs/{filesystem_uuid}/devices").iterdir())
        if len(devices) != 1:
            return False
        device = devices[0].resolve(strict=True)
        identity = (device / "dm/uuid").read_text().strip()
        return re.fullmatch(r"CRYPT-LUKS[12]-[0-9a-fA-F]{32}-.+", identity) is not None
    except OSError:
        return False


def physical_disks(filesystem_uuid):
    """Resolve Btrfs devices through dm/md and partition parents."""
    def leaves(device, ancestors):
        if device in ancestors or len(ancestors) >= 12:
            raise OSError("Unexpected block ancestry")
        children = [entry.resolve(strict=True) for entry in (device / "slaves").glob("*")]
        if children:
            return set().union(*(leaves(child, ancestors | {device}) for child in children))
        if (device / "partition").is_file():
            device = device.parent
        if "virtual" in device.parts:
            raise OSError("Virtual disk backing unknown")
        return {device}
    try:
        nodes = [link.resolve(strict=True) for link in pathlib.Path(f"/sys/fs/btrfs/{filesystem_uuid}/devices").iterdir()]
        return set().union(*(leaves(node, set()) for node in nodes))
    except OSError:
        return set()


def snapper_configuration(source):
    output = command([SNAPPER, "--csvout", "list-configs", "--columns", "config,subvolume"])
    configs = [row.get("config", "") for row in csv.DictReader(io.StringIO(output)) if row.get("subvolume") == source]
    if len(configs) != 1 or not CONFIG.fullmatch(configs[0]):
        raise ReplicationError("replication_snapper_configuration_required")
    output = command([SNAPPER, "--csvout", "--config", configs[0], "get-config", "--columns", "key,value"])
    values = {row.get("key"): row.get("value") for row in csv.DictReader(io.StringIO(output))}
    if values.get("SUBVOLUME") != source or values.get("FSTYPE") != "btrfs":
        raise ReplicationError("replication_snapper_configuration_required")
    return configs[0]


def create_snapshot(config):
    number = command([SNAPPER, "--config", config, "create", "--read-only", "--print-number",
                      "--userdata", "nexora=replication", "--description", "Nexora independent backup"], timeout=90).strip()
    if not NUMBER.fullmatch(number):
        raise ReplicationError("replication_snapshot_not_recorded")
    return number


@contextlib.contextmanager
def source_snapshot(source_fd, number, source_identity, source_mount):
    if not NUMBER.fullmatch(number):
        raise ReplicationError("replication_invalid_snapshot")
    with trusted_child(source_fd, ".snapshots", same_mount=False) as library:
        # An administrator-managed /.snapshots can be mounted separately.
        # It still must be the same source filesystem.
        output = json.loads(command([FINDMNT, "--json", "--target", f"{source_mount.rstrip('/')}/.snapshots",
                                     "--output", "UUID,FSTYPE"]))
        mounts = output.get("filesystems", [])
        if (len(mounts) != 1 or mounts[0].get("uuid") != source_identity["uuid"]
                or mounts[0].get("fstype") != "btrfs"):
            raise ReplicationError("replication_snapshot_mount_changed")
        with trusted_child(library, number) as version, trusted_child(version, "snapshot") as snapshot:
            yield snapshot


def snapshot_details(fd):
    result = command([BTRFS, "subvolume", "show", procpath(fd)], fds=(fd,))
    values = dict(line.strip().split(":", 1) for line in result.splitlines()
                  if line.strip().split(":", 1)[0] in {"UUID", "Received UUID"} and ":" in line)
    local_uuid = values.get("UUID", "").strip()
    received_uuid = values.get("Received UUID", "").strip()
    if not UUID.fullmatch(local_uuid):
        raise ReplicationError("replication_snapshot_identity_unavailable")
    readonly = command([BTRFS, "property", "get", "-t", "s", procpath(fd), "ro"], fds=(fd,)).strip()
    if readonly != "ro=true":
        raise ReplicationError("replication_snapshot_is_writable")
    return local_uuid, received_uuid


def read_manifest(store):
    try:
        file = os.open("latest.json", os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK, dir_fd=store)
    except FileNotFoundError:
        return None
    with os.fdopen(file, "rb") as manifest:
        info = os.fstat(manifest.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o077 or info.st_size > 4096:
            raise ReplicationError("replication_manifest_untrusted")
        value = json.loads(manifest.read(4097))
    if (not isinstance(value, dict) or value.get("version") != 1
            or not ARTIFACT.fullmatch(str(value.get("artifact", "")))
            or not NUMBER.fullmatch(str(value.get("snapshot", "")))
            or not UUID.fullmatch(str(value.get("source_uuid", "")))
            or not UUID.fullmatch(str(value.get("source_filesystem", "")))
            or not UUID.fullmatch(str(value.get("destination_filesystem", "")))
            or not isinstance(value.get("source_fsroot"), str)):
        raise ReplicationError("replication_manifest_invalid")
    return value


def write_manifest(store, value):
    name = f".latest-{uuid.uuid4().hex}"
    file = os.open(name, os.O_WRONLY | os.O_EXCL | os.O_CREAT | os.O_NOFOLLOW | os.O_CLOEXEC, 0o600, dir_fd=store)
    try:
        with os.fdopen(file, "w", encoding="utf-8") as manifest:
            json.dump(value, manifest, separators=(",", ":"))
            manifest.flush()
            os.fsync(manifest.fileno())
        os.replace(name, "latest.json", src_dir_fd=store, dst_dir_fd=store)
        os.fsync(store)
    finally:
        with contextlib.suppress(FileNotFoundError):
            os.unlink(name, dir_fd=store)


def publish_artifact(store, staging, artifact):
    # renameat2(RENAME_NOREPLACE) refuses to replace even an empty directory.
    try:
        rename = ctypes.CDLL(None, use_errno=True).renameat2
    except AttributeError as error:
        raise ReplicationError("replication_atomic_publish_unavailable") from error
    rename.argtypes = (ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint)
    rename.restype = ctypes.c_int
    if rename(store, os.fsencode(staging), store, os.fsencode(artifact), 1):
        raise ReplicationError("replication_atomic_publish_failed")


def matches_scope(record, job):
    return (record["source_filesystem"] == job["source_identity"]["uuid"]
            and record["source_fsroot"] == job["source_identity"]["fsroot"]
            and record["destination_filesystem"] == job["destination_identity"]["uuid"])


def verify_artifact(store, record):
    with trusted_child(store, record["artifact"], private=True) as directory, trusted_child(directory, "snapshot") as copy:
        _, received = snapshot_details(copy)
        if received != record["source_uuid"]:
            raise ReplicationError("replication_received_uuid_mismatch")


def parent_snapshot(stack, store, source, record, identity, source_mount):
    if record is None:
        return None
    trial = contextlib.ExitStack()
    try:
        verify_artifact(store, record)
        parent = trial.enter_context(source_snapshot(source, record["snapshot"], identity, source_mount))
        if snapshot_details(parent)[0] != record["source_uuid"]:
            raise ReplicationError("replication_parent_changed")
    except (ReplicationError, OSError, ValueError):
        trial.close()
        return None
    stack.enter_context(trial)
    return parent


def pipeline(snapshot, stage, parent, progress):
    # Use . from the pinned receive directory and descriptor-relative reads for send.
    args = [BTRFS, "send"]
    if parent is not None:
        args.extend(("-p", procpath(parent)))
    args.append(procpath(snapshot))
    fds = (snapshot,) if parent is None else (snapshot, parent)
    total = 0
    deadline = time.monotonic() + 12 * 60 * 60
    with subprocess.Popen(args, pass_fds=fds, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=ENV) as send:
        with subprocess.Popen([BTRFS, "receive", "."], cwd=procpath(stage), pass_fds=(stage,),
                              stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=ENV) as receive:
            try:
                os.set_blocking(receive.stdin.fileno(), False)
                os.set_blocking(send.stdout.fileno(), False)
                with selectors.DefaultSelector() as readable, selectors.DefaultSelector() as writable:
                    readable.register(send.stdout, selectors.EVENT_READ)
                    writable.register(receive.stdin, selectors.EVENT_WRITE)
                    last_update = 0.0
                    while readable.select(max(0, min(60, deadline - time.monotonic()))):
                        block = os.read(send.stdout.fileno(), 64 * 1024)
                        if not block:
                            break
                        packet = memoryview(block)
                        while packet:
                            if not writable.select(max(0, min(120, deadline - time.monotonic()))):
                                raise ReplicationError("replication_transfer_timeout")
                            written = os.write(receive.stdin.fileno(), packet)
                            packet = packet[written:]
                            total += written
                        now = time.monotonic()
                        if now - last_update >= 1:
                            progress("sending", total)
                            last_update = now
                        if now >= deadline:
                            raise ReplicationError("replication_transfer_timeout")
                    else:
                        raise ReplicationError("replication_transfer_timeout")
                receive.stdin.close()
                if send.wait(timeout=30) or receive.wait(timeout=120):
                    raise ReplicationError("replication_transfer_failed")
            except (OSError, subprocess.TimeoutExpired) as error:
                raise ReplicationError("replication_transfer_failed") from error
            finally:
                for child in (send, receive):
                    if child.poll() is None:
                        child.kill()
    return total


@contextlib.contextmanager
def backup_store(job, *, create):
    identifier = job.get("id")
    source_mount, destination_mount = job["source"], job["destination"]
    source_identity, destination_identity = job["source_identity"], job["destination_identity"]
    require_identity(source_identity)
    require_identity(destination_identity)
    if (not JOB_ID.fullmatch(str(identifier)) or source_identity["uuid"] == destination_identity["uuid"]
            or destination_mount == "/" or destination_identity["fsroot"] != "/"):
        raise ReplicationError("replication_invalid_destination")
    with contextlib.ExitStack() as stack:
        try:
            source = stack.enter_context(opened_mount(source_mount)) if create else None
        except OSError as error:
            raise ReplicationError("replication_source_absent") from error
        try:
            destination = stack.enter_context(opened_mount(destination_mount))
        except FileNotFoundError as error:
            raise ReplicationError("replication_destination_absent") from error
        except OSError as error:
            raise ReplicationError("replication_destination_unavailable") from error
        if source is not None:
            mounted(source_mount, source, source_identity, "source")
        mounted(destination_mount, destination, destination_identity, "destination")
        if not destination_support(destination_identity["uuid"]):
            raise ReplicationError("replication_encrypted_destination_required")
        if create:
            capacity = os.fstatvfs(destination)
            if capacity.f_bavail * capacity.f_frsize < 256 * 1024 * 1024:
                raise ReplicationError("replication_insufficient_space")
        root = stack.enter_context(trusted_child(destination, "NexoraBackups", create=create, private=True))
        group = stack.enter_context(trusted_child(root, "System" if source_mount == "/" else "Volumes", create=create, private=True))
        store = stack.enter_context(trusted_child(group, identifier, create=create, private=True))
        yield source, destination, store


def write_recovery_inventory(stage):
    """Record recovery hints inside the encrypted replica alongside the snapshot."""
    probes = {
        "packages": ["/usr/bin/pacman", "-Q"],
        "explicit_packages": ["/usr/bin/pacman", "-Qqe"],
        "running_kernel": ["/usr/bin/uname", "-r"],
        "block_layout": ["/usr/bin/lsblk", "--json", "--output",
                         "NAME,TYPE,FSTYPE,UUID,PARTUUID,SIZE,MOUNTPOINTS"],
        "filesystem_mounts": [FINDMNT, "--json", "--output", "TARGET,FSTYPE,UUID,FSROOT"],
        "fstab_layout": [FINDMNT, "--fstab", "--json", "--output", "TARGET,FSTYPE,UUID"],
        "systemd_services": ["/usr/bin/systemctl", "list-unit-files", "--type=service",
                             "--no-legend", "--no-pager"],
    }
    metadata = {"version": 1, "firmware": "efi" if os.path.isdir("/sys/firmware/efi") else "unknown",
                "inventory": {}, "unavailable": []}
    for key, probe in probes.items():
        try:
            result = command(probe)
            if len(result.encode("utf-8")) > 1024 * 1024:
                raise ValueError("Recovery inventory exceeds its limit")
            metadata["inventory"][key] = result
        except (OSError, ValueError, ReplicationError, subprocess.SubprocessError):
            metadata["unavailable"].append(key)
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
    with os.fdopen(os.open("recovery-inventory.json", flags, 0o600, dir_fd=stage), "w",
                   encoding="utf-8") as output:
        json.dump(metadata, output, ensure_ascii=False)
        output.write("\n")
        output.flush()
        os.fsync(output.fileno())
    os.fsync(stage)


def run_replication(job, progress):
    try:
        with backup_store(job, create=True) as (source, destination, store), contextlib.ExitStack() as stack:
            source_mount, destination_mount = job["source"], job["destination"]
            source_identity = job["source_identity"]
            current = read_manifest(store)
            if current is not None and not matches_scope(current, job):
                raise ReplicationError("replication_manifest_scope_changed")
            parent = parent_snapshot(stack, store, source, current, source_identity, source_mount)
            config = snapper_configuration(source_mount)
            mounted(source_mount, source, source_identity, "source")
            mounted(destination_mount, destination, job["destination_identity"], "destination")
            progress("snapshotting", None)
            number = create_snapshot(config)
            snapshot = stack.enter_context(source_snapshot(source, number, source_identity, source_mount))
            source_uuid, _ = snapshot_details(snapshot)
            artifact = f"snapshot-{uuid.uuid4().hex}"
            staging = f".incomplete-{uuid.uuid4().hex}"
            os.mkdir(staging, 0o700, dir_fd=store)
            with trusted_child(store, staging, private=True) as stage:
                mounted(destination_mount, destination, job["destination_identity"], "destination")
                copied = pipeline(snapshot, stage, parent, progress)
                progress("verifying", copied)
                with trusted_child(stage, "snapshot") as received:
                    if snapshot_details(received)[1] != source_uuid:
                        raise ReplicationError("replication_received_uuid_mismatch")
                if source_mount == "/":
                    write_recovery_inventory(stage)
            mounted(destination_mount, destination, job["destination_identity"], "destination")
            if snapshot_details(snapshot)[0] != source_uuid:
                raise ReplicationError("replication_snapshot_identity_unavailable")
            publish_artifact(store, staging, artifact)
            record = {"version": 1, "artifact": artifact, "snapshot": number, "source_uuid": source_uuid,
                      "source_filesystem": source_identity["uuid"], "source_fsroot": source_identity["fsroot"],
                      "destination_filesystem": job["destination_identity"]["uuid"],
                      "transfer": "incremental" if parent is not None else "full", "bytes": copied}
            write_manifest(store, record)
            source_disks = physical_disks(source_identity["uuid"])
            destination_disks = physical_disks(job["destination_identity"]["uuid"])
            warning = "Automatic replication retention is unavailable. Preserve the newest verified parent."
            if source_disks & destination_disks:
                warning += " Source and destination share physical storage."
            elif not source_disks or not destination_disks:
                warning += " Physical separation could not be verified."
            return {"artifact": artifact, "bytes": copied, "verified": True, "transfer": record["transfer"],
                    "warning": warning}
    except (OSError, ValueError, KeyError, TypeError) as error:
        raise ReplicationError("replication_unavailable") from error


def verify_replication(job, progress):
    try:
        with backup_store(job, create=False) as (_, _, store):
            record = read_manifest(store)
            if record is None:
                raise ReplicationError("replication_no_verified_copy")
            if not matches_scope(record, job):
                raise ReplicationError("replication_manifest_scope_changed")
            progress("verifying", None)
            verify_artifact(store, record)
            return {"artifact": record["artifact"], "bytes": record.get("bytes"), "verified": True}
    except (OSError, ValueError, KeyError, TypeError) as error:
        raise ReplicationError("replication_unavailable") from error
