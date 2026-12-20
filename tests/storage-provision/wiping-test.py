"""Check wipe authorization and exercise the real formatter on disposable files."""

from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "storage-provision"))
import engine
from common import StorageError
from wiping import probe, wipe_disk, wipe_node

ID = "a" * 32
DRIVE = {"id": "b" * 32, "revision": "c" * 64}
WIPEFS = shutil.which("wipefs")
SFDISK = shutil.which("sfdisk")
MKFS = shutil.which("mkfs.ext4")


def request(**changes):
    return {"id": ID, "wipe": DRIVE, "confirm": "/dev/sda", "reviewed_at": engine.stamp(), **changes}


class DriveWipeTest(unittest.TestCase):
    def test_invalid_or_expired_request_cannot_queue(self):
        for changes in ({"confirm": "/dev/../sda"}, {"reviewed_at": 0}, {"wipe": {"id": "bad"}}, {"extra": True}):
            with self.subTest(changes=changes), patch.object(engine, "acquire"), patch.object(engine, "state_path") as path:
                path.return_value.exists.return_value = False
                with patch.object(engine, "queue_job") as queue, self.assertRaises(StorageError):
                    engine.submit_wipe(request(**changes), "owner", background=True)
                queue.assert_not_called()

    def test_protected_drive_never_queues(self):
        with (patch.object(engine, "acquire"), patch.object(engine, "state_path") as path,
              patch.object(engine, "discover_disks", return_value=[]), patch.object(engine, "queue_job") as queue):
            path.return_value.exists.return_value = False
            with self.assertRaisesRegex(StorageError, "changed"):
                engine.submit_wipe(request(), "owner", background=True)
            queue.assert_not_called()

    def test_interrupted_after_first_write_stays_protected(self):
        disk = SimpleNamespace(path="/dev/sda")
        job = {"id": ID, "drive": DRIVE, "operation": "wipe", "account": "owner", "target": disk.path,
               "erase_started": False, "status": "running"}
        def fail_midway(_disk, started):
            started()
            raise StorageError("fixture interrupted")
        with (patch.object(engine, "account", return_value=SimpleNamespace(pw_name="owner")),
              patch.object(engine, "preflight_wipe", return_value=disk),
              patch("wiping.wipe_disk", side_effect=fail_midway)):
            self.assertEqual(engine.work_wipe(job, lambda stage: None, lambda: None), 1)
        self.assertEqual(job["status"], "partial")
        self.assertEqual(engine.unfinished_wipe_drives([job]), {DRIVE["id"]})

    def test_partition_signatures_are_wiped_before_the_whole_disk(self):
        with tempfile.TemporaryDirectory(prefix="nexora-wipe-layout-") as scratch:
            block = Path(scratch)
            whole = block / "8:0"
            child = whole / "sda1"
            child.mkdir(parents=True)
            (child / "partition").write_text("1")
            (block / "8:1").symlink_to(child)
            table = (("gpt", "0x200", "", ""),)
            filesystem = (("ext4", "0x438", "fsid", ""),)
            disk = SimpleNamespace(path="/dev/sda", identity=("/dev/sda", "8:0", "42", "stable", (
                ("sda", (("type", "disk"), ("maj:min", "8:0")), (), table),
                ("sda1", (("type", "part"), ("maj:min", "8:1")), (), filesystem),
            )))
            signatures = {10: filesystem, 11: table}
            order = []
            def erase(fd):
                order.append(fd)
                signatures[fd] = ()
            with (patch("wiping.BLOCK", block), patch("wiping.os.open", side_effect=[10, 11]),
                  patch("wiping.os.close"), patch("wiping.pinned_identity"),
                  patch("wiping.probe", side_effect=signatures.__getitem__), patch("wiping.wipe_node", side_effect=erase)):
                wipe_disk(disk, lambda: None)
            self.assertEqual(order, [10, 11])

    @unittest.skipUnless(WIPEFS and SFDISK and MKFS, "util-linux and ext4 tools required")
    def test_wipe_filesystem_signatures_and_detect_gpt_on_disposable_images(self):
        with tempfile.TemporaryDirectory(prefix="nexora-wipe-images-") as scratch:
            root = Path(scratch)
            partition = root / "partition.img"
            disk = root / "disk.img"
            unrelated = root / "unrelated.img"
            for path in (partition, disk, unrelated):
                with path.open("xb") as handle:
                    handle.truncate(64 * 1024**2)
            for path in (partition, unrelated):
                subprocess.run([MKFS, "-q", "-F", str(path)], check=True)
            subprocess.run([SFDISK, str(disk)], input="label: gpt\n,16M,L\n",
                           text=True, check=True, capture_output=True)
            with disk.open("rb") as handle:
                self.assertIn("gpt", {entry[0] for entry in probe(handle.fileno())})
            with partition.open("rb") as handle:
                self.assertIn("ext4", {entry[0] for entry in probe(handle.fileno())})
                wipe_node(handle.fileno())
                self.assertEqual(probe(handle.fileno()), ())
            with unrelated.open("rb") as handle:
                self.assertIn("ext4", {entry[0] for entry in probe(handle.fileno())})


if __name__ == "__main__":
    unittest.main()
