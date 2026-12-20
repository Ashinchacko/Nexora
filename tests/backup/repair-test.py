#!/usr/bin/env python3
"""Verify that helper repair does not run onboarding or start seed backups."""
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import call, patch


sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "backup" / "infra"))
import policy


def root_job(identifier, calendar):
    return {"id": identifier, "kind": "btrfs", "source": "/", "destination": "/target", "calendar": calendar,
            "source_identity": {"uuid": "source", "fstype": "btrfs", "fsroot": "/@"},
            "destination_identity": {"uuid": "destination", "fstype": "btrfs", "fsroot": "/"}}


class RepairTests(unittest.TestCase):
    def test_repair_recreates_missing_scheduled_timer_preserves_other_units(self):
        existing = {"jobs": [
            root_job("existing", "daily"),
            root_job("missing", "weekly"),
            root_job("masked", "daily"),
            root_job("manual", None),
            {"id": "retired", "kind": "folder", "source": "/data", "calendar": "daily"},
        ]}
        with tempfile.TemporaryDirectory() as directory:
            units = Path(directory)
            overridden = units / "nexora-backup-job-existing.timer"
            overridden.write_bytes(b"administrator-owned content")
            masked = units / "nexora-backup-job-masked.timer"
            masked.symlink_to("/dev/null")
            path_lstat = Path.lstat
            def lstat(path, *args, **kwargs):
                if path == masked:
                    info = list(path_lstat(path, *args, **kwargs))
                    info[4] = 0
                    return policy.os.stat_result(info)
                return path_lstat(path, *args, **kwargs)

            with (
                patch.object(policy, "UNITS", units),
                patch.object(policy, "protected_file") as protected,
                patch.object(policy, "calendar_value", side_effect=lambda value: value),
                patch.object(policy, "checked_call") as checked,
                patch.object(Path, "lstat", lstat),
            ):
                policy.timers(existing, repair=True)
            self.assertEqual(overridden.read_bytes(), b"administrator-owned content")
            self.assertTrue(masked.is_symlink())
            self.assertEqual(
                (units / "nexora-backup-job-missing.timer").read_bytes(),
                policy.timer_text("missing", "weekly"),
            )
            self.assertFalse((units / "nexora-backup-job-manual.timer").exists())
            self.assertFalse((units / "nexora-backup-job-retired.timer").exists())
            protected.assert_called_once_with(overridden)
            self.assertEqual(checked.call_args_list, [
                call("/usr/bin/systemctl", "daemon-reload"),
                call("/usr/bin/systemctl", "enable", "--now", "nexora-backup-job-missing.timer"),
            ])

    def test_repair_leaves_seed_marker_and_policy_bytes_untouched(self):
        existing = {"version": 1, "jobs": [{"id": "root", "calendar": "daily"}]}
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "backup-jobs.json"
            marker = config.parent / "backup-initial-pending"
            config.write_text("keep existing policy exactly")
            marker.write_text("root\n")
            with (
                patch.object(policy, "POLICY", config),
                patch.object(policy.os, "geteuid", return_value=0),
                patch.object(policy, "read_policy", return_value=existing),
                patch.object(policy, "timers") as timers,
                patch.object(policy, "configure") as configure,
                patch.object(policy, "checked_call") as checked,
            ):
                policy.main(["--repair"])
            timers.assert_called_once_with(existing, repair=True)
            configure.assert_not_called()
            checked.assert_not_called()
            self.assertEqual(config.read_text(), "keep existing policy exactly")
            self.assertEqual(marker.read_text(), "root\n")

    def test_repair_requires_existing_policy(self):
        with (
            patch.object(policy.os, "geteuid", return_value=0),
            patch.object(policy, "read_policy", return_value=None),
            patch.object(policy, "configure") as configure,
        ):
            with self.assertRaisesRegex(policy.PolicyError, "existing backup policy"):
                policy.main(["--repair"])
        configure.assert_not_called()


if __name__ == "__main__":
    unittest.main()
