"""Optional Btrfs format verification on newly created sparse regular files."""

import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


MKFS = shutil.which("mkfs.btrfs")
BTRFS = shutil.which("btrfs")


@unittest.skipUnless(MKFS and BTRFS, "btrfs-progs required")
class BtrfsImages(unittest.TestCase):
    def test_supported_storage_profiles(self):
        for data, metadata, count in (
            ("single", "dup", 1),
            ("raid0", "raid0", 1), ("raid0", "raid0", 2),
            ("raid1", "raid1", 2), ("raid1", "raid1", 3),
            ("raid10", "raid10", 3), ("raid10", "raid10", 4),
        ):
            with self.subTest(profile=data), tempfile.TemporaryDirectory(prefix="nexora-provision-images-") as scratch:
                paths = []
                for number in range(count):
                    image = Path(scratch) / f"member-{number}.img"
                    with image.open("xb") as handle:
                        handle.truncate((2 + (number % 2)) * 1024**3)
                    paths.append(str(image))
                subprocess.run([MKFS, "-K", "-d", data, "-m", metadata, "-L", "Nexora_Fixture", "--", *paths],
                               check=True, capture_output=True, env={**os.environ, "LC_ALL": "C"})
                fsids, members = set(), set()
                for path in paths:
                    output = subprocess.check_output([BTRFS, "inspect-internal", "dump-super", path], text=True)
                    self.assertEqual(re.findall(r"^num_devices\s+(\d+)$", output, re.M), [str(count)])
                    fsids.add(re.search(r"^fsid\s+(\S+)$", output, re.M)[1])
                    members.add(re.search(r"^dev_item.uuid\s+(\S+)$", output, re.M)[1])
                self.assertEqual(len(fsids), 1)
                self.assertEqual(len(members), count)
                tree = subprocess.check_output(
                    [BTRFS, "inspect-internal", "dump-tree", "--noscan", "-t", "chunk", *paths], text=True)
                data_suffix = r"(?:\|single)?" if data == "single" else r"\|" + data.upper()
                self.assertRegex(tree, r"type\s+DATA" + data_suffix + r"\s")
                self.assertRegex(tree, r"type\s+METADATA\|" + metadata.upper() + r"\s")


if __name__ == "__main__":
    unittest.main()
