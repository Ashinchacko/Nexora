"""Topology fixtures only. Never invoke block utilities or open actual device nodes."""
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy" / "storage"))
import inventory
from common import LABEL, StorageError


class InventoryTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.tree = []
        self.signatures = {}
        self.enterContext(patch.object(inventory, "run", side_effect=self.run_fixture))
        self.enterContext(patch.object(inventory, "_verify_node"))
        self.write("etc/fstab", "")
        self.write("proc/swaps", "Filename Type Size Used Priority\n")
        self.write("proc/self/mountinfo", "1 0 8:1 / / rw - ext4 /dev/sda1 rw\n")
        system = self.add("sda", "8:0")
        self.add("sda1", "8:1", "part", system, fstype="ext4", mountpoints=["/"])
        self.data = self.add("sdb", "8:16", tran="usb", rota=False)

    def run_fixture(self, *args):
        if args[0] == "lsblk":
            self.assertIn("--tree", args)
            return json.dumps({"blockdevices": self.tree})
        self.assertEqual(args[:3], ("wipefs", "--no-act", "--json"))
        self.assertNotIn("--all", args)
        return json.dumps({"signatures": self.signatures.get(args[-1], [])})

    def write(self, name, value):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(value)

    def add(self, name, number, kind="disk", parent=None, **extra):
        row = {key.lower(): None for key in inventory._COLUMNS.split(",")}
        row.update(name=name, kname=name, type=kind, path="/dev/" + name, size=1024**3,
                   serial="serial-" + name, ro=False, tran="sata", rota=True, vendor="Vendor",
                   model="Model", mountpoints=[None], children=[])
        row["maj:min"] = number
        row.update(extra)
        (self.tree if parent is None else parent["children"]).append(row)
        directory = self.root / "sys/class/block" / name
        if kind == "part":
            path = directory.parent / parent["kname"] / name
            path.mkdir()
            directory.symlink_to(path)
            (path / "partition").write_text("1")
        else:
            (directory / "slaves").mkdir(parents=True)
        (directory / "holders").mkdir()
        (directory / "dev").write_text(number)
        (directory / "diskseq").write_text("42")
        return row

    def discover(self):
        return {d.path: d for d in inventory._discover(self.root)}

    def test_sata_root_and_nonblank_external_disk(self):
        self.signatures["/dev/sdb"] = [{"type": "ext4", "offset": "0x438", "label": "archive", "uuid": "123"}]
        disks = self.discover()
        self.assertIn("operating system", disks["/dev/sda"].reasons)
        device = disks["/dev/sdb"]
        self.assertFalse(device.reasons)
        self.assertIn("USB SSD", device.model)
        self.assertIn("archive", " ".join(device.signatures))
        self.assertIn("UUID=123", " ".join(device.signatures))

    def test_nvme_os_under_encryption_lvm_and_md(self):
        nvme = self.add("nvme0n1", "259:0", tran="nvme")
        part = self.add("nvme0n1p2", "259:2", "part", nvme)
        crypt = self.add("dm-0", "253:0", "crypt", part)
        volume = self.add("dm-1", "253:1", "lvm", crypt)
        self.add("md3", "9:3", "raid1", volume)
        self.write("proc/self/mountinfo", "1 0 9:3 / / rw - ext4 /dev/md3 rw\n")
        self.assertIn("operating system", self.discover()["/dev/nvme0n1"].reasons)

    def test_protect_all_btrfs_members_and_unmounted_matching_uuid(self):
        self.add("sdc", "8:32", fstype="btrfs", uuid="fsid")
        self.write("proc/self/mountinfo", "1 0 0:25 /@ / rw - btrfs /dev/root rw\n")
        self.write("sys/fs/btrfs/fsid/devices/sda1/dev", "8:1")
        self.write("sys/fs/btrfs/fsid/devices/sdb/dev", "8:16")
        self.assertTrue(all("active Btrfs member" in disk.reasons for disk in self.discover().values()))
        self.write("sys/fs/btrfs/fsid/devices/unknown/dev", "8:90")
        with self.assertRaises(StorageError):
            self.discover()

    def test_protect_mounted_efi_configured_swap_and_claimed_disks(self):
        self.add("sdb1", "8:17", "part", self.data, mountpoints=["/data"])
        self.add("sdc", "8:32", parttype="c12a7328-f81f-11d2-ba4b-00a0c93ec93b")
        self.add("sdd", "8:48", uuid="backup")
        self.add("sde", "8:64")
        self.add("sdf", "8:80", fstype="crypto_LUKS")
        self.add("sdg", "8:96", fstype="LVM2_member")
        self.add("sdh", "8:112", fstype="linux_raid_member")
        self.add("zram0", "253:0")
        self.write("etc/fstab", "UUID=backup /data btrfs noauto 0 0\n")
        self.write("proc/swaps", "Filename Type Size Used Priority\n/dev/sde partition 10 0 1\n"
                   "/swapfile file 10 0 1\n/dev/zram0 partition 10 0 1\n")
        disks = self.discover()
        self.assertNotIn("/dev/zram0", disks)
        self.assertTrue(all(d.reasons for d in disks.values()))
        self.assertEqual(disks["/dev/sdb"].mounts, ("/data",))

    def test_ambiguous_ids_and_unresolved_system_are_blocked(self):
        self.add("sdc", "8:32", serial=self.data["serial"])
        self.assertTrue(all(d.reasons for d in self.discover().values()))
        self.write("proc/self/mountinfo", "1 0 0:19 / / rw - overlay overlay rw\n")
        with self.assertRaises(StorageError):
            self.discover()

    def test_kernel_replacement_partition_and_signature_changes_affect_identity(self):
        def fingerprint():
            return self.discover()["/dev/sdb"].identity

        seen = {fingerprint()}
        self.write("sys/class/block/sdb/diskseq", "99")
        seen.add(fingerprint())
        self.data["wwn"] = "changed"
        seen.add(fingerprint())
        child = self.add("sdb1", "8:17", "part", self.data)
        seen.add(fingerprint())
        child["partuuid"] = "newuuid"
        seen.add(fingerprint())
        self.signatures["/dev/sdb1"] = [{"type": "ext4", "offset": "0x438", "uuid": "abc"}]
        seen.add(fingerprint())
        self.assertEqual(len(seen), 6)

    def test_existing_pool_label_even_in_secondary_signature_aborts(self):
        self.signatures["/dev/sdb"] = [{"type": "btrfs", "offset": "0x10040", "label": LABEL}]
        with self.assertRaises(StorageError):
            self.discover()

    def test_loop_backing_remote_and_placeholder_identity_are_protected(self):
        self.add("loop1", "7:1", "loop")
        self.write("sys/class/block/loop1/loop/backing_file", "/dev/sdb")
        self.add("sdc", "8:32", tran="iscsi")
        self.add("sdd", "8:48", wwn="0x00000000")
        disks = self.discover()
        self.assertIn("active loop backing device", disks["/dev/sdb"].reasons)
        self.assertIn("remote storage transport", disks["/dev/sdc"].reasons)
        self.assertTrue(disks["/dev/sdd"].reasons)

    def test_unknown_holder_and_hidden_partitions_abort(self):
        (self.root / "sys/class/block/sdb/holders/dm-7").mkdir()
        with self.assertRaises(StorageError):
            self.discover()
        (self.root / "sys/class/block/sdb/holders/dm-7").rmdir()
        self.write("sys/class/block/sdb/sdb1/partition", "1")
        with self.assertRaises(StorageError):
            self.discover()


if __name__ == "__main__":
    unittest.main()
