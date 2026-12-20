"""Manual backup routing and Discover integration without host mutations."""

from contextlib import nullcontext
from pathlib import Path
from datetime import datetime, timezone
from types import SimpleNamespace
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy/backup/infra"))
import applications
import engine
import manual


class ManualBackupTest(unittest.TestCase):
    def setUp(self):
        self.jobs = {
            "root": {"kind": "btrfs", "source": "/"},
            "folder": {"kind": "folder", "source": "/srv/files"},
            applications.ID: {"kind": "application", "source": "PostgreSQL database"},
        }

    def test_batch_only_enqueues_explicit_server_jobs(self):
        with patch.object(manual.policy, "checked_call") as command:
            manual.launch(self.jobs, ["folder", applications.ID], "server", set())
        command.assert_called_once_with("/usr/bin/systemctl", "start", "--no-block",
            "nexora-backup-manual@folder.service", "nexora-backup-manual@immich-database.service")
        for identifiers in (["root"], ["unknown"], ["folder", "folder"]):
            with self.assertRaises(ValueError):
                manual.units_for(self.jobs, identifiers, "server")

    def test_queued_and_active_jobs_are_not_submitted_twice(self):
        for prefix in ("job", "manual", "verify"):
            with patch.object(manual.policy, "checked_call") as command:
                with self.assertRaisesRegex(ValueError, "active or queued"):
                    manual.launch(self.jobs, ["folder"], "run", {f"nexora-backup-{prefix}@folder.service"})
            command.assert_not_called()
        with self.assertRaisesRegex(ValueError, "Verification is unavailable"):
            manual.units_for(self.jobs, [applications.ID], "verify")

    def test_next_schedule_reads_the_generated_timer_name(self):
        with patch.object(engine, "systemd_property", return_value="Sun 2026-12-20 10:00:00 UTC") as lookup:
            expected = int(datetime(2026, 12, 20, 10, tzinfo=timezone.utc).timestamp() * 1000)
            self.assertEqual(engine.next_time("folder"), expected)
        lookup.assert_called_once_with("nexora-backup-job-folder.timer", "NextElapseUSecRealtime")

    def test_schedule_changes_only_selected_job_and_preserves_manual_access(self):
        current = {"version": 1, "jobs": [
            {"id": "one", "kind": "snapshot", "calendar": "daily", "retention": {"daily": 7}},
            {"id": "two", "kind": "folder", "calendar": "weekly"},
        ]}
        with tempfile.TemporaryDirectory() as scratch:
            directory = Path(scratch)
            unit = directory / "nexora-backup-job-one.timer"
            unit.write_bytes(manual.policy.timer_text("one", "daily"))
            with (patch.object(manual.policy, "UNITS", directory),
                  patch.object(manual.policy, "read_policy", return_value=current),
                  patch.object(manual.policy, "protected_file", return_value=unit.stat()),
                  patch.object(manual.policy, "checked_call") as command,
                  patch.object(manual, "policy_lock", return_value=nullcontext()),
                  patch.object(engine, "locked", return_value=nullcontext(True)),
                  patch.object(engine, "load_jobs", return_value={job["id"]: job for job in current["jobs"]}),
                  patch.object(engine, "systemd_property", return_value=None),
                  patch.object(engine, "atomic") as save,
                  patch.object(engine, "jobs_for_running", return_value={}),
                  patch.object(engine, "publish")):
                manual.set_schedule(engine, "one", None, {"daily": 3})
            self.assertFalse(unit.exists())
        self.assertEqual(save.call_args.args[1]["jobs"], [
            {"id": "one", "kind": "snapshot", "calendar": None, "retention": {"daily": 3}},
            current["jobs"][1],
        ])
        self.assertEqual(command.call_args_list[0].args[-3:], ("disable", "--now", unit.name))
        self.assertEqual(manual.units_for({"one": {"kind": "snapshot", "source": "/srv"}},
                                          ["one"], "run"), ["nexora-backup-manual@one.service"])

    def test_immich_configuration_is_only_marked_if_exactly_selected(self):
        project = "/home/test/.local/state/nexora-apps/immich/project"
        jobs = {"app-files": {"kind": "folder", "source": project},
                "other": {"kind": "folder", "source": "/home/test"}}
        with (patch.object(engine, "load_jobs", return_value=jobs),
              patch.object(applications, "describe", return_value=(self.jobs[applications.ID], project))):
            available = engine.jobs_for_running()
        self.assertEqual(available["app-files"]["application"], "Immich configuration")
        self.assertNotIn("application", available["other"])
        self.assertIn(applications.ID, available)

    def test_database_uses_existing_rootless_worker_and_verifies_fresh_result(self):
        user = SimpleNamespace(pw_name="owner")
        before = (user, None, {"config": {"backupEnabled": True}, "backupAt": 90})
        after = (user, None, {"config": {"backupEnabled": True}, "backupAt": 110})
        with (patch.object(applications, "state", side_effect=[before, after]),
              patch.object(applications.time, "time", return_value=100),
              patch.object(applications, "run_as", return_value=SimpleNamespace(returncode=0)) as helper):
            result = applications.run_database({}, lambda stage: None)
        helper.assert_called_once_with(user, "/usr/bin/systemctl", "--user", "start",
                                       applications.SERVICE, timeout=3960)
        self.assertEqual(result["artifact"], "immich-110")
        with (patch.object(applications, "state", return_value=before),
              patch.object(applications.time, "time", return_value=100),
              patch.object(applications, "run_as", return_value=SimpleNamespace(returncode=0))):
            with self.assertRaisesRegex(ValueError, "did not report"):
                applications.run_database({}, lambda stage: None)


if __name__ == "__main__":
    unittest.main()
