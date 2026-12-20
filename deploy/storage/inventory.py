"""Read-only inventory used before selection and again before destructive approval."""

import json
import os
from pathlib import Path
import re
import stat
from collections import Counter, defaultdict
from dataclasses import dataclass

from common import LABEL, StorageError, run


@dataclass(frozen=True)
class Disk:
    path: str
    model: str
    serial: str
    size: int
    signatures: tuple[str, ...]
    mounts: tuple[str, ...]
    reasons: tuple[str, ...]
    identity: tuple


_COLUMNS = (
    "NAME,KNAME,PATH,TYPE,MAJ:MIN,PKNAME,SIZE,VENDOR,MODEL,SERIAL,WWN,TRAN,ROTA,RO,RM,"
    "FSTYPE,UUID,LABEL,PTTYPE,PTUUID,PARTTYPE,PARTUUID,PARTLABEL,START,MOUNTPOINTS"
)
_PROTECTED_TYPES = {
    "linux_raid_member", "crypto_luks", "crypto_luks2", "lvm2_member",
    "lvm1_member", "zfs_member", "bitlocker", "bcache", "isw_raid_member",
}
# EFI system partition, BIOS boot, extended boot loader, MD, LVM and LUKS.
_PROTECTED_PARTS = {
    "c12a7328-f81f-11d2-ba4b-00a0c93ec93b", "21686148-6449-6e6f-744e-656564454649",
    "bc13c2ff-59e6-4262-a352-b275fd6f7172", "a19d880f-05fc-4d3b-a006-743f0f84911e",
    "e6d6d379-f507-44c2-a23c-238f2a3df928", "ca7d7ccb-63ed-4c53-861c-1742536059cc",
    "0xef", "0xfd", "0x8e",
}


def _unescape(s):
    return re.sub(r"\\([0-7]{3})", lambda m: chr(int(m[1], 8)), s)


def _display(value):
    # Firmware strings, labels and mount points can be supplied by the disk.
    return "".join(c if c.isprintable() else "?" for c in str(value or "")).strip()


def _verify_node(path, number):
    st = os.stat(path)
    if not stat.S_ISBLK(st.st_mode) or f"{os.major(st.st_rdev)}:{os.minor(st.st_rdev)}" != number:
        raise StorageError(f"Block device changed during discovery: {path}")


def _tree():
    raw = json.loads(run("lsblk", "--json", "--bytes", "--tree", "--output", _COLUMNS))
    nodes = {}
    children = defaultdict(set)
    numbers = {}
    paths = {}

    def visit(item, parent=None):
        name, number = item["kname"], item["maj:min"]
        if not re.fullmatch(r"[A-Za-z0-9_.!+-]+", name) or name in (".", ".."):
            raise StorageError("Unrecognized kernel block device name")
        if not re.fullmatch(r"[0-9]+:[0-9]+", number) or numbers.setdefault(number, name) != name:
            raise StorageError("Inconsistent block device numbers")
        node = {k: v for k, v in item.items() if k not in ("children", "pkname")}
        if nodes.setdefault(name, node) != node:
            raise StorageError(f"Inconsistent device metadata for {name}")
        for path in (item["path"], "/dev/" + name):
            if not path.startswith("/dev/") or paths.setdefault(path, name) != name:
                raise StorageError("Ambiguous device path")
        if parent:
            children[parent].add(name)
        for child in item.get("children", []):
            visit(child, name)

    for item in raw["blockdevices"]:
        visit(item)
    return nodes, children, numbers, paths


def _closure(name, children):
    found, pending = set(), [name]
    while pending:
        node = pending.pop()
        if node not in found:
            found.add(node)
            pending.extend(children[node])
    return found


def _probe(name):
    # Listing only. In particular, never pass --all or an erase offset.
    data = json.loads(run("wipefs", "--no-act", "--json", "--output",
                          "TYPE,OFFSET,UUID,LABEL", "--", "/dev/" + name))
    return tuple(sorted((entry["type"], str(entry["offset"]), entry.get("uuid") or "",
                         entry.get("label") or "") for entry in data["signatures"]))


def _discover(root, *, reserved_label=LABEL):
    nodes, children, numbers, paths = _tree()
    blocked = defaultdict(set)
    mounts = defaultdict(set)
    tags = defaultdict(set)
    block = root / "sys/class/block"
    edges = {}
    disks = []
    for name, row in nodes.items():
        if reserved_label is not None and row["label"] == reserved_label:
            raise StorageError(f"Existing {LABEL} signature detected. No storage changes made.")
        for key in ("label", "uuid", "partuuid", "partlabel"):
            if row[key]:
                tags[key.upper(), row[key]].add(name)
        if row["type"] == "disk" and not name.startswith(("loop", "ram", "zram", "fd", "sr", "nbd")):
            disks.append(name)
            for entry in (block / name).iterdir():
                if (entry / "partition").is_file() and entry.name not in children[name]:
                    raise StorageError(f"Incomplete partition tree for {name}")
        for mount in row["mountpoints"] or ():
            if mount:
                mounts[name].add(mount)
        directory = block / name
        if (directory / "dev").read_text().strip() != row["maj:min"]:
            raise StorageError("Block topology changed during discovery")
        edges[name] = {}
        for relation in ("holders", "slaves"):
            if relation == "slaves" and row["type"] == "part" and not (directory / relation).exists():
                continue
            peers = sorted(entry.name for entry in (directory / relation).iterdir())
            edges[name][relation] = tuple(peers)
            for peer in peers:
                if peer not in nodes:
                    raise StorageError(f"Unresolved {relation} relationship on {name}")
                lower, upper = (name, peer) if relation == "holders" else (peer, name)
                children[lower].add(upper)
                blocked[lower].add("active dependency: " + upper)
        if row["type"] == "part":
            # Require sysfs and lsblk to agree on partition ancestry.
            parent = directory.resolve(strict=True).parent.name
            if parent not in nodes or name not in children[parent]:
                raise StorageError(f"Cannot confirm partition owner for {name}")

    def resolve(source):
        key, eq, value = source.partition("=")
        if eq and key in ("UUID", "PARTUUID", "LABEL", "PARTLABEL"):
            return tags[key, value]
        if source.startswith("/dev/"):
            name = paths.get(source) or paths.get(os.path.realpath(source))
            if name:
                return {name}
        return set()

    # A loop can claim an entire disk or partition without registering as
    # a holder. Files on ordinary mounts are already covered by mountinfo.
    for name, item in nodes.items():
        if item["type"] == "loop":
            backing = block / name / "loop/backing_file"
            if backing.exists():
                source = _unescape(backing.read_text().strip())
                if source.startswith("/dev/"):
                    owners = resolve(source)
                    if not owners:
                        raise StorageError("Cannot trace loop backing device")
                    for owner in owners:
                        blocked[owner].add("active loop backing device")

    # Mountinfo's major:minor for Btrfs is a virtual subvolume number.
    # Query every active FSID rather than relying on one reported source.
    btrfs_members = set()
    active_fsids = set()
    btrfs_root = root / "sys/fs/btrfs"
    if btrfs_root.exists():
        for fs in btrfs_root.iterdir():
            if fs.name == "features":
                continue
            active_fsids.add(fs.name.casefold())
            members = list((fs / "devices").iterdir())
            if not members:
                raise StorageError("Btrfs device membership could not be verified")
            for entry in members:
                number = (entry / "dev").read_text().strip()
                if number not in numbers:
                    raise StorageError("Unresolved active Btrfs device")
                member = numbers[number]
                btrfs_members.add(member)
                blocked[member].add("active Btrfs member")
    roots = set()
    for line in (root / "proc/self/mountinfo").read_text().splitlines():
        left, right = line.split(" - ", 1)
        fields = left.split()
        target = _unescape(fields[4])
        kind, source = right.split()[:2]
        source = _unescape(source)
        owners = {numbers[fields[2]]} if fields[2] in numbers else resolve(source)
        if kind == "btrfs" and source == "/dev/root" and not owners:
            owners = {name for name, node in nodes.items() if target in (node["mountpoints"] or [])}
        if kind == "btrfs" and (not owners or not owners <= btrfs_members):
            raise StorageError("Cannot confirm all mounted Btrfs members")
        if not owners and (target == "/" or source.startswith("/dev/")):
            raise StorageError(f"Cannot resolve backing device for {_display(target)}")
        for owner in owners:
            mounts[owner].add(target)
        if target == "/":
            roots.update(owners)
    if not roots or not all(any(name in _closure(d, children) for d in disks) for name in roots):
        raise StorageError("Cannot trace the operating system to a physical disk")

    swaps = (root / "proc/swaps").read_text().splitlines()
    if not swaps or not swaps[0].startswith("Filename"):
        raise StorageError("Cannot verify active swap")
    for line in swaps[1:]:
        path, kind = line.split()[:2]
        path = _unescape(path)
        if kind == "file":
            # The backing filesystem is already protected by mountinfo.
            if not any(path.startswith(m.rstrip("/") + "/") for locations in mounts.values() for m in locations):
                raise StorageError("Cannot resolve active swap file")
            continue
        owners = resolve(path)
        if not owners:
            raise StorageError("Cannot resolve active swap device")
        for owner in owners:
            blocked[owner].add("active swap")

    configured = set()
    for line in (root / "etc/fstab").read_text().splitlines():
        fields = line.partition("#")[0].split()
        if len(fields) < 2:
            continue
        source, target = map(_unescape, fields[:2])
        owners = resolve(source)
        configured.add(source)
        if target in ("/", "/boot", "/boot/efi", "/efi", "/home") and not owners:
            raise StorageError(f"Cannot resolve configured system mount {target}")
        for owner in owners:
            blocked[owner].add("configured in fstab: " + _display(target))

    groups = {disk: _closure(disk, children) for disk in disks}
    ids = {name: (nodes[name]["wwn"] or nodes[name]["serial"] or "").strip() for name in disks}
    normalized = {name: re.sub(r"[^0-9a-z]", "", key.lower().removeprefix("0x"))
                  for name, key in ids.items()}
    counts = Counter(normalized.values())
    result = []
    for disk, members in sorted(groups.items()):
        row = nodes[disk]
        path = "/dev/" + disk
        _verify_node(path, row["maj:min"])
        seq = (block / disk / "diskseq").read_text().strip()
        reasons, signatures, locations, fingerprint = set(), set(), set(), []
        identifier = normalized[disk]
        if (not seq.isdecimal() or int(seq) < 1 or counts[identifier] != 1
                or not identifier.strip("0") or identifier in {"unknown", "none", "na", "noserial"}):
            reasons.add("ambiguous or missing hardware identity")
        transport = (row["tran"] or "").casefold()
        if transport in {"iscsi", "fc", "fcoe", "tcp", "rdma", "nvme-fabrics"}:
            reasons.add("remote storage transport")
        if disk.startswith("nvme"):
            controller = re.match(r"nvme[0-9]+", disk)
            if controller:
                protocol = root / "sys/class/nvme" / controller[0] / "transport"
                if protocol.exists() and protocol.read_text().strip() != "pcie":
                    reasons.add("non-local NVMe transport")
        if row["ro"] not in (False, 0) or int(row["size"]) <= 0:
            reasons.add("read-only or empty device")
        if not re.fullmatch(r"(?:sd[a-z]+|hd[a-z]+|nvme[0-9]+n[0-9]+|vd[a-z]+|xvd[a-z]+|mmcblk[0-9]+)", disk):
            reasons.add("unsupported device type")
        for name in sorted(members):
            item = nodes[name]
            locations.update(mounts[name])
            reasons.update(blocked[name])
            if name in roots:
                reasons.add("operating system")
            if item["type"] not in ("disk", "part"):
                reasons.add("active " + _display(item["type"]))
            if item["type"] == "part":
                signatures.add(f"/dev/{name} partition ({item['size']} bytes)")
            if (item["parttype"] or "").lower() in _PROTECTED_PARTS:
                reasons.add("protected boot or volume partition")
            metadata = tuple((key, str(item.get(key))) for key in sorted(item))
            probes = ()
            if item["type"] in ("disk", "part") and int(item["size"]) > 0:
                _verify_node("/dev/" + name, item["maj:min"])
                probes = _probe(name)
            fingerprint.append((name, metadata, tuple(sorted(edges[name].items())), probes))
            kinds = {item["fstype"], item["pttype"]} | {p[0] for p in probes}
            for kind, uuid, label in [(p[0], p[2], p[3]) for p in probes] + [
                (item["fstype"], item["uuid"] or "", item["label"] or "")
            ]:
                if uuid and uuid.casefold() in active_fsids:
                    reasons.add("active Btrfs member")
                if (uuid and "UUID=" + uuid in configured) or (label and "LABEL=" + label in configured):
                    reasons.add("configured in fstab")
                if kind and (uuid or label):
                    detail = " ".join(filter(None, ("UUID=" + _display(uuid) if uuid else "",
                                                    "label=" + _display(label) if label else "")))
                    signatures.add(f"/dev/{name} {_display(kind)} {detail}")
            if reserved_label is not None and any(p[3] == reserved_label for p in probes):
                raise StorageError(f"Existing {LABEL} signature detected. No storage changes made.")
            for kind in filter(None, kinds):
                if not any(sig.startswith(f"/dev/{name} {_display(kind)} ") for sig in signatures):
                    signatures.add(f"/dev/{name} {_display(kind)}")
                if kind.lower() in _PROTECTED_TYPES or "raid_member" in kind.lower():
                    reasons.add("protected volume: " + _display(kind))
        if locations:
            reasons.add("mounted or active")
        if (block / disk / "diskseq").read_text().strip() != seq:
            raise StorageError(f"{path} changed during discovery")
        transport = _display(row["tran"]).upper()
        medium = "HDD" if row.get("rota") is True else "SSD" if row.get("rota") is False else ""
        model = " ".join(filter(None, (_display(row["vendor"]), _display(row["model"])))) or "Unknown"
        kind = " ".join(filter(None, (transport, medium)))
        result.append(Disk(path, f"{model} ({kind})" if kind else model,
                           _display(row["serial"] or row["wwn"]) or "Unavailable", int(row["size"]),
                           tuple(sorted(signatures)), tuple(sorted(map(_display, locations))), tuple(sorted(reasons)),
                           (path, row["maj:min"], seq, ids[disk], tuple(fingerprint))))
    return result


def discover(*, reserved_label=LABEL) -> list[Disk]:
    try:
        return _discover(Path("/"), reserved_label=reserved_label)
    except (OSError, ValueError, TypeError, KeyError, IndexError, AttributeError) as error:
        raise StorageError("Incomplete or inconsistent storage inventory. No disk is safe to select.") from error
