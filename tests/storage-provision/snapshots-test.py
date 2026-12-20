"""Test protection registration without mounting storage or starting services."""

import contextlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

root = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(root / "deploy" / "storage-provision"))
sys.path.insert(0, str(root / "deploy" / "backup" / "infra"))

import policy
import snapshots


def plan(profile="recommended", **values):
    return {"id": "0123456789abcdef" * 2, "name": "Media", "target": "/Storage/Media",
            "subvolume": "data", "snapshot": profile, **values}


class SnapshotProvisioningTest(unittest.TestCase):
    def test_skip_works_without_backup_infrastructure(self):
        with patch.object(snapshots, "backup_policy") as dependencies:
            snapshots.preflight_snapshots(plan("skip"))
            self.assertIsNone(snapshots.configure_snapshots(plan("skip"), "example"))
        dependencies.assert_not_called()

    def test_manual_uses_retention_and_remains_unscheduled(self):
        configured = snapshots.validated_job(plan("manual"), policy)
        self.assertEqual(configured["calendar"], None)
        self.assertEqual(configured["retention"]["daily"], 7)
        self.assertEqual(configured["kind"], "snapshot")

    def test_custom_requires_checked_calendar_and_real_retention(self):
        with self.assertRaises(snapshots.SnapshotSetupError):
            snapshots.validated_job(plan("custom", calendar="daily", daily=True, weekly=0, monthly=0), policy)
        with patch.object(policy, "calendar_value", return_value="weekly") as validate:
            job = snapshots.validated_job(plan("custom", calendar="weekly", daily=0, weekly=4, monthly=0), policy)
        validate.assert_called_once_with("weekly")
        self.assertEqual(job["calendar"], "weekly")

    def test_preflight_rejects_existing_job_or_snapper_config(self):
        request = plan("manual")
        existing = {"version": 1, "jobs": [{"id": "existing", "source": request["target"]}]}
        with tempfile.TemporaryDirectory() as directory:
            with (patch.object(snapshots, "backup_policy", return_value=policy),
                  patch.object(policy, "UNITS", Path(directory)),
                  patch.object(snapshots, "read_current", return_value=(existing, None)),
                  patch.object(policy, "checked_call") as execute):
                with self.assertRaisesRegex(snapshots.SnapshotSetupError, "existing backup job"):
                    snapshots.preflight_snapshots(request)
                execute.assert_not_called()

            with (patch.object(snapshots, "backup_policy", return_value=policy),
                  patch.object(policy, "UNITS", Path(directory)),
                  patch.object(snapshots, "read_current", return_value=({"jobs": []}, None)),
                  patch.object(policy, "checked_call", return_value="config,subvolume\nprevious,/Storage/Media\n")):
                with self.assertRaisesRegex(snapshots.SnapshotSetupError, "existing Snapper"):
                    snapshots.preflight_snapshots(request)

    def test_policy_append_preserves_previous_entries_and_mode(self):
        existing = {"version": 1, "jobs": [{"id": "existing", "local_extension": 42}]}
        job = snapshots.validated_job(plan("manual"), policy)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "backup-jobs.json"
            path.write_text(json.dumps(existing), encoding="utf-8")
            path.chmod(0o600)
            info = path.stat()
            with (patch.object(policy, "POLICY", path),
                  patch.object(snapshots, "read_current", return_value=(existing, info))):
                snapshots.append_job(policy, existing, info, job)
            self.assertEqual(json.loads(path.read_text())["jobs"], [existing["jobs"][0], job])
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)

    def test_append_aborts_if_an_unrelated_writer_changed_policy(self):
        original = {"version": 1, "jobs": [{"id": "existing"}]}
        updated = {"version": 1, "jobs": [{"id": "new"}]}
        job = snapshots.validated_job(plan("manual"), policy)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "backup-jobs.json"
            path.write_text(json.dumps(updated), encoding="utf-8")
            info = path.stat()
            with (patch.object(policy, "POLICY", path),
                  patch.object(snapshots, "read_current", return_value=(updated, info))):
                with self.assertRaisesRegex(snapshots.SnapshotSetupError, "changed"):
                    snapshots.append_job(policy, original, info, job)
            self.assertEqual(json.loads(path.read_text()), updated)

    def test_initial_runs_after_registration_and_before_enabling_timer(self):
        calls = Mock()
        identity = {"uuid": "fixture", "fstype": "btrfs", "fsroot": "/data"}
        with (patch.object(snapshots, "backup_policy", return_value=policy),
              patch.object(snapshots, "policy_lock", return_value=contextlib.nullcontext()),
              patch.object(snapshots, "read_current", return_value=({"jobs": []}, None)),
              patch.object(snapshots, "verify_availability"),
              patch.object(snapshots, "mounted_identity", return_value=(identity, "55")),
              patch.object(snapshots.os.path, "lexists", return_value=False),
              patch.object(snapshots, "append_job", calls.append),
              patch.object(policy, "checked_call", calls.snapper),
              patch.object(policy, "timers", calls.timers),
              patch.object(snapshots.subprocess, "run", calls.initial)):
            calls.initial.return_value = subprocess.CompletedProcess([], 0)
            identifier = snapshots.configure_snapshots(plan("manual"), "fixture")
        self.assertEqual([call[0] for call in calls.mock_calls], ["snapper", "snapper", "append", "initial", "timers"])
        self.assertEqual(calls.append.call_args.args[-1]["destination_identity"], identity)
        self.assertEqual(calls.initial.call_args.args[0][-1], f"nexora-backup-job@{identifier}.service")


if __name__ == "__main__":
    unittest.main()
