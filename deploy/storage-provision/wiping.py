"""Remove signatures from one reviewed, unused physical drive."""

from contextlib import ExitStack
import json
import os
from pathlib import Path
import re

from common import StorageError
from decommission import descriptor_command, pinned_identity

BLOCK = Path("/sys/dev/block")
FLAGS = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC


def probe(fd):
    raw = descriptor_command(fd, "wipefs", "--no-act", "--json", "--output",
                             "TYPE,OFFSET,UUID,LABEL", "--", f"/proc/self/fd/{fd}")
    rows = json.loads(raw)["signatures"]
    return tuple(sorted((row["type"], str(row["offset"]), row.get("uuid") or "", row.get("label") or "")
                        for row in rows))


def wipe_node(fd):
    # wipefs takes its own exclusive block-device claim, as well as a BSD lock.
    # Passing a pinned descriptor keeps the same device selected across opens.
    descriptor_command(fd, "wipefs", "--all", "--lock=nonblock", "--", f"/proc/self/fd/{fd}")


def wipe_disk(disk, mark_started):
    path, number, sequence, _, nodes = disk.identity
    whole = (BLOCK / number).resolve(strict=True)
    if path != disk.path or not 1 <= len(nodes) <= 64:
        raise StorageError("The reviewed drive has an invalid partition inventory.")
    expected = {name for name, metadata, _, _ in nodes if dict(metadata)["type"] == "part"}

    def check_children():
        present = {child.name for child in whole.iterdir() if (child / "partition").is_file()}
        if present != expected:
            raise StorageError("The partition layout changed. Review the drive again.")

    with ExitStack() as whole_pin, ExitStack() as partition_pins:
        check_children()
        reviewed = []
        for name, fields, _, signatures in sorted(nodes, key=lambda node: "/dev/" + node[0] == path):
            metadata = dict(fields)
            device = "/dev/" + name
            if not re.fullmatch(r"[a-z0-9]+", name) or metadata["type"] not in ("disk", "part"):
                raise StorageError("The reviewed device tree contains unsupported storage.")
            resolved = (BLOCK / metadata["maj:min"]).resolve(strict=True)
            if device == path:
                if resolved != whole or metadata["type"] != "disk":
                    raise StorageError("The reviewed whole drive changed.")
            elif name not in expected or resolved.parent != whole or resolved.name != name:
                raise StorageError("An unrelated partition was found.")
            fd = os.open(device, FLAGS)
            pins = whole_pin if device == path else partition_pins
            pins.callback(os.close, fd)
            identity = {"dev_t": metadata["maj:min"], "diskseq": sequence}
            pinned_identity(fd, identity)
            if probe(fd) != signatures:
                raise StorageError("Drive signatures changed. Review the drive again.")
            reviewed.append((fd, identity, signatures))
        if not reviewed or reviewed[-1][1]["dev_t"] != number or not reviewed[-1][2]:
            raise StorageError("No verified, reusable partition table or whole-drive signature was found.")

        # Keep the whole-drive identity pinned. Partition descriptors are closed
        # before wipefs requests that the kernel reread the partition table.
        for fd, identity, signatures in reviewed[:-1]:
            pinned_identity(fd, identity)
            if probe(fd) != signatures:
                raise StorageError("A partition signature changed. Review the drive again.")
            if signatures:
                mark_started()
                wipe_node(fd)
                if probe(fd):
                    raise StorageError("A partition still contains a signature.")
        partition_pins.close()
        fd, identity, signatures = reviewed[-1]
        pinned_identity(fd, identity)
        if probe(fd) != signatures:
            raise StorageError("The whole-drive signatures changed. Review the drive again.")
        check_children()
        mark_started()
        wipe_node(fd)
        pinned_identity(fd, identity)
        if probe(fd):
            raise StorageError("The drive still contains a signature.")
