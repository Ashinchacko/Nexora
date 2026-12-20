"""Read-only maintenance contract fixtures. Uses no actual filesystem operations."""

from contextlib import nullcontext
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

root = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(root / "deploy" / "storage-provision"), str(root / "deploy" / "storage")]
from common import StorageError
import maintenance


FSID = "12345678-1234-1234-1234-123456789abc"
TARGET = "/Storage/Media"
USAGE = "Data,RAID1: Size:1024, Used:512\nMetadata,RAID1: Size:1024, Used:512\n"
STATUS = "Scrub started: Wed Apr 10 12:34:56 2023\nStatus: running\nBytes scrubbed: 13.76GiB (48.59%)\nError summary: no errors found\n"


class MaintenanceTest(unittest.TestCase):
    def test_observed_status_and_progress(self):
        self.assertEqual(maintenance._parse_scrub(STATUS), (
            "running", "Wed Apr 10 12:34:56 2023", 48, "no errors found"))
        self.assertEqual(maintenance._parse_scrub("Status: surprise"), (None, None, None, None))

    def test_only_matching_raid_profiles_are_qualified(self):
        self.assertTrue(maintenance._raid_profile(USAGE))
        self.assertFalse(maintenance._raid_profile(USAGE.replace("Data,RAID1", "Data,single")))
        self.assertFalse(maintenance._raid_profile(USAGE + "Data,RAID10: Size:256\n"))

    def test_device_counters_are_aggregated_without_device_paths(self):
        counters = "\n".join(f"[{device}].{name} {count}" for device, count in (
            ("/dev/sda", 3), ("/dev/sdb", 9)) for name in maintenance.COUNTERS)
        expected = {name: 12 for name in maintenance.COUNTERS}
        self.assertEqual(maintenance._parse_device_errors(counters), expected)
        self.assertIsNone(maintenance._parse_device_errors("\n".join(counters.splitlines()[1:])))
        self.assertIsNone(maintenance._parse_device_errors(""))

    def test_anchor_target_must_be_exact_and_uuid_must_remain_mounted(self):
        with patch.object(maintenance, "_mounts", return_value=[{"uuid": FSID, "target": TARGET, "id": 22}]):
            self.assertEqual(maintenance._matched_mount(FSID, Path(TARGET))["id"], 22)
            with self.assertRaises(StorageError):
                maintenance._matched_mount("a" * 36, Path(TARGET))
            for path in ("/Storage/Media/subdir", "/Storage/../etc", "/boot", "/Storage//Media"):
                with self.assertRaises(StorageError):
                    maintenance._target(path)

    def test_inspection_preserves_missing_observations(self):
        with (patch.object(maintenance, "_mounts", return_value=[{"uuid": FSID, "target": TARGET}]),
              patch.object(maintenance, "_anchored", return_value=nullcontext((22, "/proc/self/fd/22"))),
              patch.object(maintenance, "_command", side_effect=[USAGE, STATUS, StorageError("No counters")])):
            arrays = maintenance.inspect_arrays()
        self.assertEqual(len(arrays), 1)
        self.assertEqual(arrays[0]["status"], "running")
        self.assertIsNone(arrays[0]["device_errors"])

    def test_scrub_only_accepts_fixed_no_repair_action(self):
        for action, args in (("start", ("start", "-r", "-B")), ("cancel", ("cancel",))):
            with (patch.object(maintenance, "_anchored", return_value=nullcontext((22, "/proc/self/fd/22"))),
                  patch.object(maintenance, "_command", side_effect=[USAGE, ""]) as command):
                maintenance.scrub(FSID, TARGET, action)
                self.assertEqual(command.call_args.args, ("btrfs", "scrub", *args, "/proc/self/fd/22"))
        with (patch.object(maintenance, "_anchored", return_value=nullcontext((22, "/proc/self/fd/22"))),
              patch.object(maintenance, "_command", return_value=USAGE) as command):
            with self.assertRaises(StorageError):
                maintenance.scrub(FSID, TARGET, "resume")
            self.assertEqual(command.call_count, 1)


if __name__ == "__main__":
    unittest.main()
