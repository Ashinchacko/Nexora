"""Exercise Btrfs signature retirement and reuse on temporary regular files."""

import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "storage-provision"))
import engine
import mounting
from common import StorageError


MKFS = shutil.which("mkfs.btrfs")
BTRFS = shutil.which("btrfs")
WIPEFS = shutil.which("wipefs")
BLKID = shutil.which("blkid")


def scratch_member(root, name):
    path = root / name
    with path.open("xb") as handle:
        handle.truncate(2 * 1024**3)
    return path


def command(*args, **kwargs):
    return subprocess.run(args, check=True, capture_output=True, text=True,
                          env={**os.environ, "LC_ALL": "C"}, **kwargs)


def filesystem_uuid(path):
    return command(BLKID, "-p", "-s", "UUID", "-o", "value", "--", path).stdout.strip()


@unittest.skipUnless(MKFS and BTRFS and WIPEFS and BLKID, "Btrfs and util-linux tools required")
class DecommissionImages(unittest.TestCase):
    def check_retirement(self, profile, count):
        with tempfile.TemporaryDirectory(prefix="nexora-delete-images-") as scratch:
            root = Path(scratch).resolve()
            members = [scratch_member(root, f"member-{number}.img") for number in range(count)]
            independent = scratch_member(root, "independent-backup.img")
            metadata = "dup" if profile == "single" else profile
            command(MKFS, "-K", "-d", profile, "-m", metadata, "-L", "TestStorage", "--", *members)
            command(MKFS, "-K", "-d", "single", "-m", "dup", "-L", "Independent_Fixture", "--", independent)
            independent_uuid = filesystem_uuid(independent)
            old_uuid = filesystem_uuid(members[0])
            self.assertTrue(old_uuid)
            for path in members:
                self.assertEqual(filesystem_uuid(path), old_uuid)

            storage = root / "Storage"
            storage.mkdir()
            target = storage / "TestStorage"
            target.mkdir()
            plan = {"target": str(target), "label": "TestStorage", "subvolume": "files", "account": "fixture"}
            # Start with an old successful creation whose record has no filesystem UUID.
            jobs = [{"status": "succeeded", "plan": plan}]

            def image_inventory():
                found = []
                for path in [*members, independent]:
                    probe = subprocess.run([BLKID, "-p", "-o", "export", "--", path], check=False,
                                           capture_output=True, text=True)
                    self.assertIn(probe.returncode, (0, 2), probe.stderr)
                    if probe.returncode == 0:
                        fields = dict(line.split("=", 1) for line in probe.stdout.splitlines() if "=" in line)
                        found.append({"label": fields["LABEL"]})
                return found

            with (patch.object(mounting, "STORAGE", storage), patch.object(mounting, "_local_account"),
                  patch.object(mounting, "run"), patch.object(mounting.pool, "_mounts", return_value=[]),
                  patch.object(mounting.pool, "_read_fstab", return_value=(b"", None)),
                  patch.object(mounting.pool, "_inventory", side_effect=image_inventory)):
                for _ in range(2):
                    with self.assertRaisesRegex(StorageError, "filesystem uses this label"):
                        mounting.check_target(plan, engine.recorded_mount_targets(jobs))
                    self.erase_images(members, root)
                    self.assertEqual(filesystem_uuid(independent), independent_uuid)
                    jobs.append({"operation": "remove" if profile == "single" else "delete", "status": "succeeded",
                                 "uuid": old_uuid, "target": str(target)})
                    self.assertEqual(engine.job_name_conflicts(jobs), {})
                    mounting.check_target(plan, engine.recorded_mount_targets(jobs))
                    command(MKFS, "-K", "-d", profile, "-m", metadata, "-L", "TestStorage", "--", *members)
                    new_uuid = filesystem_uuid(members[0])
                    self.assertTrue(new_uuid)
                    self.assertNotEqual(new_uuid, old_uuid)
                    self.assertIn({"label": "TestStorage"}, image_inventory())
                    for path in members:
                        self.assertEqual(filesystem_uuid(path), new_uuid)
                    jobs.append({"operation": "create", "status": "succeeded", "fsid": new_uuid, "plan": plan})
                    old_uuid = new_uuid
            tree = command(BTRFS, "inspect-internal", "dump-tree", "--noscan", "-t", "chunk", *members)
            for kind, allocation in (("DATA", profile), ("METADATA", metadata)):
                suffix = r"(?:\|single)?" if allocation == "single" else r"\|" + re.escape(allocation)
                self.assertRegex(tree.stdout, re.compile(r"type\s+" + kind + suffix + r"\s", re.IGNORECASE),
                                 tree.stderr)
            self.assertEqual(filesystem_uuid(independent), independent_uuid)

    def erase_images(self, members, root):
        for path in members:
            # The disposable analogue of the worker's pinned-device operation.
            self.assertEqual(path.resolve().parent, root)
            descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
            try:
                info = os.fstat(descriptor)
                self.assertTrue(stat.S_ISREG(info.st_mode))
                self.assertEqual(info.st_nlink, 1)
                command(WIPEFS, "--all", "--types", "btrfs", "--lock=nonblock", "--",
                        f"/proc/self/fd/{descriptor}", pass_fds=(descriptor,))
            finally:
                os.close(descriptor)
            probe = subprocess.run([BLKID, "-p", "-o", "export", "--", path], check=False,
                                   capture_output=True, text=True)
            self.assertEqual(probe.returncode, 2, probe.stdout + probe.stderr)

    def test_release_and_reinitialize_standalone(self):
        self.check_retirement("single", 1)

    def test_release_and_reinitialize_raid0(self):
        for count in (1, 2):
            with self.subTest(count=count):
                self.check_retirement("raid0", count)

    def test_release_and_reinitialize_raid1(self):
        self.check_retirement("raid1", 2)

    def test_release_and_reinitialize_raid10(self):
        for count in (3, 4):
            with self.subTest(count=count):
                self.check_retirement("raid10", count)


if __name__ == "__main__":
    unittest.main()
