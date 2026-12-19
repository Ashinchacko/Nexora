"""Mock complete mount transactions without creating devices or invoking system tools."""
import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy" / "storage"))
import pool
from common import LABEL, OPTIONS, SUBVOL, StorageError


UUID = "75117942-a862-4935-bd4a-5b262544bac1"


class PoolTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.target = self.root / "Storage" / "main"
        self.tab = self.root / "fstab"
        self.original = b"# pre-existing entries\nUUID=test / ext4 defaults 0 1"
        self.tab.write_bytes(self.original)
        self.tab.chmod(0o640)
        self.mounts = {}
        self.paths = ["/dev/fake-b", "/dev/fake-c"]
        self.commands = []
        self.devices = []
        self.mode = "RAID1"
        self.failure = None
        self.out = io.StringIO()
        self.enterContext(contextlib.redirect_stdout(self.out))
        self.enterContext(patch("subprocess.Popen", side_effect=AssertionError("unexpected command")))
        self.enterContext(patch.multiple(pool, FSTAB=self.tab, TARGET=str(self.target),
                                        RUNTIME=self.root, run=self.run_command))
        self.enterContext(patch.object(pool.os, "statvfs", return_value=SimpleNamespace(
            f_blocks=100, f_frsize=4096, f_bavail=55)))

    def formatted(self):
        self.devices = [dict(path=p, fstype="btrfs", label=LABEL, uuid=UUID) for p in self.paths]

    def create(self):
        self.formatted()
        pool.create_mount(UUID, self.mode.lower(), self.paths)

    def run_command(self, *args):
        self.commands.append(args)
        if args[0] == "lsblk":
            return json.dumps({"blockdevices": self.devices})
        if args[:2] == ("findmnt", "--verify"):
            if self.failure == "invalid" and Path(args[-1]) != self.tab:
                raise StorageError("invalid fstab")
            if self.failure == "verify" and self.mounts and Path(args[-1]) == self.tab:
                raise StorageError("installed table failed verification")
            return ""
        if args[0] == "findmnt":
            rows = list(self.mounts.values())
            if "--mountpoint" in args:
                rows = [row for row in rows if row["target"] == args[-1]]
            return json.dumps({"filesystems": rows})
        if args[0] == "mount":
            path = args[-1]
            permanent = path == str(self.target)
            if permanent and self.failure == "mount":
                raise StorageError("mount failed")
            if not permanent:
                self.assertIn("rw,subvolid=5", args)
                self.assertEqual(Path(path).parent.stat().st_mode & 0o777, 0o700)
            self.mounts[path] = dict(target=path, uuid=UUID, fstype="btrfs", options="rw",
                                     fsroot="/" + SUBVOL if permanent else "/", id=11)
            if self.failure == "interrupt" and permanent:
                raise KeyboardInterrupt
            if self.failure == "top_interrupt" and not permanent:
                raise KeyboardInterrupt
            if self.failure == "unexpected" and permanent:
                self.mounts[path]["uuid"] = "unexpected"
            return ""
        if args[0] == "umount":
            self.assertIn(args[1], self.mounts)
            del self.mounts[args[1]]
            return ""
        if args[:3] == ("btrfs", "filesystem", "show"):
            return (f"Label: '{LABEL}'  uuid: {UUID}\n  Total devices {len(self.paths)} FS bytes used 512\n"
                    + "".join(f"  devid {i} size 1000 used 500 path {p}\n"
                              for i, p in enumerate(self.paths, 1)))
        if args[:3] == ("btrfs", "filesystem", "usage"):
            metadata = "SINGLE" if self.failure == "mixed" else self.mode
            return (f"   Device missing: 0\nData,{self.mode}: Size:1000, Used:500\n"
                    f"Metadata,{metadata}: Size:1000, Used:500\n")
        if args[:3] == ("btrfs", "subvolume", "create"):
            self.assertEqual(Path(args[-1]).name, SUBVOL)
            return ""
        if args[:3] == ("btrfs", "subvolume", "show"):
            name = "other" if self.failure == "subvol" and args[-1] == str(self.target) else SUBVOL
            return f"   Name: {name}\n   Top level ID: 5\n"
        if args == ("systemctl", "daemon-reload"):
            return ""
        self.fail(f"Unexpected command {args}")

    def test_create_then_verify_existing_without_changes(self):
        self.assertFalse(pool.inspect_existing())
        self.create()
        self.assertEqual(self.tab.read_bytes(), self.original +
                         f"\nUUID={UUID} {self.target} btrfs {OPTIONS} 0 0\n".encode())
        self.assertEqual(self.tab.stat().st_mode & 0o777, 0o640)
        backup, = self.root.glob("fstab.nexora-backup-*")
        self.assertEqual(backup.read_bytes(), self.original)
        self.assertEqual(backup.stat().st_mode & 0o777, 0o640)
        self.commands.clear()
        self.assertTrue(pool.inspect_existing())
        pool.assert_storage_mounted()
        self.assertFalse(any(c[0] in {"mount", "umount", "systemctl"} for c in self.commands))
        self.assertIn("Available", self.out.getvalue())
        self.assertEqual(list(self.mounts), [str(self.target)])

    def test_raid10(self):
        self.paths += ["/dev/fake-d", "/dev/fake-e"]
        self.mode = "RAID10"
        self.create()
        self.assertTrue(pool.inspect_existing())

    def test_no_writer_access_on_unmounted_or_partial_pool(self):
        with self.assertRaises(StorageError):
            pool.assert_storage_mounted()
        self.formatted()
        with self.assertRaises(StorageError):
            pool.inspect_existing()
        self.assertFalse(self.target.exists())
        self.assertEqual(self.tab.read_bytes(), self.original)

    def test_conflicting_fstab_or_target(self):
        self.tab.write_text(f"LABEL={LABEL} /elsewhere btrfs defaults 0 0\n")
        with self.assertRaises(StorageError):
            pool.inspect_existing()
        self.tab.write_bytes(self.original)
        self.target.parent.mkdir()
        self.target.symlink_to(self.root)
        with self.assertRaises(StorageError):
            pool.inspect_existing()
        self.target.unlink()
        self.target.mkdir()
        (self.target / "existing").write_text("keep")
        with self.assertRaises(StorageError):
            pool.inspect_existing()
        self.assertEqual((self.target / "existing").read_text(), "keep")

    def test_mount_validation_and_interruption_rollback(self):
        for failure in ["invalid", "mount", "verify", "interrupt", "top_interrupt", "subvol", "mixed"]:
            with self.subTest(failure=failure):
                self.failure = failure
                with self.assertRaises((StorageError, KeyboardInterrupt)):
                    self.create()
                self.assertEqual(self.tab.read_bytes(), self.original)
                self.assertEqual(self.tab.stat().st_mode & 0o777, 0o640)
                self.assertEqual(self.mounts, {})
                self.assertFalse(list(self.root.glob("nexora-pool-*")))
                self.assertFalse(list(self.root.glob(".fstab.*")))

    def test_never_unmount_a_different_filesystem(self):
        self.failure = "unexpected"
        with self.assertRaises(StorageError):
            self.create()
        self.assertIn(str(self.target), self.mounts)
        self.assertNotIn(("umount", str(self.target)), self.commands)
        self.assertEqual(self.tab.read_bytes(), self.original)

    def test_no_write_on_mismatch_or_duplicate(self):
        self.create()
        self.commands.clear()
        self.devices.pop()
        with self.assertRaises(StorageError):
            pool.inspect_existing()
        self.formatted()
        self.tab.write_bytes(self.tab.read_bytes() * 2)
        with self.assertRaises(StorageError):
            pool.inspect_existing()
        self.assertFalse(any(c[0] in {"mount", "umount", "systemctl"} for c in self.commands))


if __name__ == "__main__":
    unittest.main()
