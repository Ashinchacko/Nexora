"""Exercise Btrfs signature retirement and reuse on temporary regular files."""

import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tempfile
import unittest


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
            command(MKFS, "-K", "-d", profile, "-m", "dup" if profile == "single" else profile, "-L", "Removal_Fixture", "--", *members)
            command(MKFS, "-K", "-d", "single", "-m", "dup", "-L", "Independent_Fixture", "--", independent)
            independent_uuid = filesystem_uuid(independent)
            old_uuid = filesystem_uuid(members[0])
            self.assertTrue(old_uuid)
            for path in members:
                self.assertEqual(filesystem_uuid(path), old_uuid)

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
            self.assertEqual(filesystem_uuid(independent), independent_uuid)

            # Reinitialize without force to verify the signatures no longer block formatting.
            command(MKFS, "-K", "-d", profile, "-m", "dup" if profile == "single" else profile, "-L", "Reused_Fixture", "--", *members)
            new_uuid = filesystem_uuid(members[0])
            self.assertTrue(new_uuid)
            self.assertNotEqual(new_uuid, old_uuid)
            for path in members:
                self.assertEqual(filesystem_uuid(path), new_uuid)
            tree = command(BTRFS, "inspect-internal", "dump-tree", "--noscan", "-t", "chunk", *members).stdout
            self.assertRegex(tree, r"type\s+DATA\|" + re.escape(profile if profile == "single" else profile.upper()) + r"\s")
            self.assertEqual(filesystem_uuid(independent), independent_uuid)

    def test_standalone_signature_removal_leaves_unrelated_image(self):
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
