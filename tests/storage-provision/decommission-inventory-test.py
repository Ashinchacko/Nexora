"""Prove read-only RAID eligibility checks reject ambiguous or protected arrays."""

from dataclasses import replace
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "storage-provision"))
import engine
import decommission_inventory as evidence
from common import StorageError
from inventory import Disk


ARRAY_UUID = "16c2119b-be68-4855-8b44-c8e982a515be"
MEMBER_UUID = "be4704a8-cd5d-4b85-9d26-1d67d405b445"
MOUNT = "/Storage/Archive"

SHOW = f"""Label: 'Archive'  uuid: {ARRAY_UUID}
\tTotal devices 2 FS bytes used 3145728
\tdevid    1 size 2147483648 used 217710592 path /dev/sda
\tdevid    2 size 2147483648 used 217710592 path /dev/sdb
"""

USAGE = """Overall:
    Device size:                  4294967296
    Device allocated:              435421184
    Device unallocated:           3859546112
    Device missing:                        0
    Used:                            3145728
Data,RAID1: Size:1073741824, Used:1048576 (0.10%)
Metadata,RAID1: Size:1073741824, Used:1048576 (0.10%)
System,RAID1: Size:8388608, Used:4096 (0.05%)
"""


def member(**overrides):
    node = (
        "sda", (("type", "disk"), ("fstype", "btrfs"), ("uuid", ARRAY_UUID)),
        (), (("btrfs", "0x10040", ARRAY_UUID, "Archive"),),
    )
    disk = Disk("/dev/sda", "Fixture model", "Fixture serial", 2 * 1024**3,
                ("/dev/sda btrfs Archive",), (MOUNT,), ("active Btrfs member", "mounted or active"),
                ("/dev/sda", "8:0", "10", "serial-fixture", (node,)))
    return replace(disk, **overrides)


class DecommissionInventoryTests(unittest.TestCase):
    def test_mountinfo_retains_non_utf8_kernel_path_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "mountinfo"
            path.write_bytes(b"14 8 8:1 / /tmp/raw-\xff rw - ext4 /dev/sda1 rw\n")
            self.assertEqual(evidence.os.fsencode(evidence._mountinfo(path)[0]["target"]), b"/tmp/raw-\xff")

    def test_open_files_and_unreadable_process_evidence_block_deletion(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            proc, volume = root / "proc", root / "storage"
            volume.mkdir()
            target = volume / "open.txt"
            target.touch()
            task = proc / "912345"
            for folder in (task / "fd", task / "ns", proc / "self/ns"):
                folder.mkdir(parents=True)
            namespace = proc / "self/ns/mnt"
            namespace.touch()
            (task / "ns/mnt").symlink_to(namespace)
            (task / "comm").write_bytes(b"storage-test\n")
            descriptor = task / "fd/0"
            descriptor.symlink_to(target)
            review = {"mount_records": [], "mount": str(volume), "members": [], "uuid": ARRAY_UUID}
            self.assertEqual(evidence._consumer_inventory(review, proc=proc), ["Process: storage-test (PID 912345)"])
            descriptor.unlink()
            (task / "maps").write_text("7ff0-7ff1 r--p 00000000 malformed 42 /other\n")
            with self.assertRaisesRegex(StorageError, "Could not verify storage use"):
                evidence._consumer_inventory(review, proc=proc)

    def test_definition_reader_rejects_paths_outside_configuration_and_changed_parents(self):
        with tempfile.TemporaryDirectory(prefix="nexora-definition-fixture-") as directory:
            root = Path(directory)
            allowed = root / "config"
            allowed.mkdir()
            outside = root / "outside"
            outside.mkdir()
            (outside / "example.service").write_text("[Unit]\n", encoding="utf-8")
            definition = allowed / "safe.service"
            definition.write_text("[Unit]\n", encoding="utf-8")
            self.assertEqual(evidence._definition_text(definition, (allowed,)), "[Unit]\n")
            with self.assertRaisesRegex(StorageError, "outside its configuration"):
                evidence._definition_text(outside / "example.service", (allowed,))
            link = allowed / "changed"
            link.symlink_to(outside, target_is_directory=True)
            with self.assertRaises(OSError):
                evidence._definition_text(link / "example.service", (allowed,))

    def test_mount_membership_rejects_missing_duplicate_and_wrong_filesystem(self):
        label, paths = evidence._parse_members(SHOW, ARRAY_UUID)
        self.assertEqual(label, "Archive")
        self.assertEqual(paths, ["/dev/sda", "/dev/sdb"])
        single = "\n".join(line for line in SHOW.splitlines() if not line.endswith("/dev/sdb"))
        self.assertEqual(evidence._parse_members(single.replace("Total devices 2", "Total devices 1"), ARRAY_UUID),
                         ("Archive", ["/dev/sda"]))
        for show in (
            SHOW.replace("Total devices 2", "Total devices 3"),
            SHOW.replace("/dev/sdb", "/dev/sda"),
            SHOW.replace("path /dev/sdb", "path missing"),
            SHOW.replace(ARRAY_UUID, MEMBER_UUID),
        ):
            with self.subTest(show=show), self.assertRaises((StorageError, ValueError)):
                evidence._parse_members(show, ARRAY_UUID)

    def test_mixed_or_missing_raid_profiles_are_rejected(self):
        report = evidence._parse_usage(USAGE)
        self.assertEqual(report[0], "raid1")
        self.assertEqual(report[2], 3145728)
        report = evidence._parse_usage(USAGE.replace("RAID1", "RAID10"))
        self.assertEqual(report[0], "raid10")
        report = evidence._parse_usage(USAGE.replace("RAID1", "RAID0"))
        self.assertEqual(report[0], "raid0")
        for metadata in ("DUP", "single"):
            standalone = USAGE.replace("Data,RAID1", "Data,single").replace("Metadata,RAID1", f"Metadata,{metadata}")
            self.assertEqual(evidence._parse_usage(standalone)[0], "single")
        for usage in (
            USAGE.replace("Metadata,RAID1", "Metadata,DUP"),
            USAGE.replace("Data,RAID1", "Data,RAID0"),
            USAGE.replace("Device missing:                        0", "Device missing: 2147483648"),
            USAGE.replace("    Used:                            3145728\n", ""),
        ):
            with self.subTest(usage=usage), self.assertRaises((StorageError, ValueError)):
                evidence._parse_usage(usage)

    def test_whole_disk_member_rejects_system_boot_and_unreviewed_mounts(self):
        with patch.object(evidence, "_member_uuid", return_value=MEMBER_UUID):
            result = evidence._member(member(), ARRAY_UUID, {MOUNT})
            self.assertEqual(result["path"], "/dev/sda")
            self.assertEqual(result["member_uuid"], MEMBER_UUID)
            for disk in (
                member(reasons=("operating system",)),
                member(reasons=("configured in fstab: /boot",)),
                member(mounts=("/home",)),
                member(serial=""),
            ):
                with self.subTest(disk=disk), self.assertRaises((StorageError, ValueError)):
                    evidence._member(disk, ARRAY_UUID, {MOUNT})


if __name__ == "__main__":
    unittest.main()
