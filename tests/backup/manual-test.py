"""Manual System Backup routing without host mutations."""

from contextlib import nullcontext
from pathlib import Path
from datetime import datetime, timezone
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy/backup/infra"))
import engine
import manual


def root_job(kind="btrfs"):
    root = {"uuid": "root-uuid", "fstype": "btrfs", "fsroot": "/@"}
    return {"kind": kind, "source": "/", "source_identity": root,
            "destination": "/backup" if kind == "btrfs" else "/",
            "destination_identity": {"uuid": "target-uuid", "fstype": "btrfs", "fsroot": "/"} if kind == "btrfs" else root}


class ManualBackupTest(unittest.TestCase):
    def setUp(self):
        self.jobs = {"root": root_job(), "snapshot": root_job("snapshot"),
                     "folder": {"kind": "folder", "source": "/srv/files"},
                     "application": {"kind": "application", "source": "PostgreSQL database"}}

    def test_dispatch_accepts_only_one_root_job(self):
        with patch.object(manual.policy, "checked_call") as command:
            manual.launch(self.jobs, ["root"], "run", set())
        command.assert_called_once_with("/usr/bin/systemctl", "start", "--no-block", "nexora-backup-manual@root.service")
        for identifiers in (["root", "snapshot"], ["unknown"], ["folder"], ["application"]):
            with self.assertRaises(ValueError):
                manual.units_for(self.jobs, identifiers, "run")
        with self.assertRaises(ValueError):
            manual.units_for(self.jobs, ["root"], "server")

    def test_queued_and_active_jobs_are_not_submitted_twice(self):
        for prefix in ("job", "manual", "verify"):
            with patch.object(manual.policy, "checked_call") as command:
                with self.assertRaisesRegex(ValueError, "active or queued"):
                    manual.launch(self.jobs, ["root"], "run", {f"nexora-backup-{prefix}@root.service"})
            command.assert_not_called()
        self.assertEqual(manual.units_for(self.jobs, ["root"], "verify"), ["nexora-backup-verify@root.service"])
        with self.assertRaisesRegex(ValueError, "independent system backups"):
            manual.units_for(self.jobs, ["snapshot"], "verify")

    def test_next_schedule_reads_the_generated_timer_name(self):
        with patch.object(engine, "systemd_property", return_value="Sun 2026-12-20 10:00:00 UTC") as lookup:
            expected = int(datetime(2026, 12, 20, 10, tzinfo=timezone.utc).timestamp() * 1000)
            self.assertEqual(engine.next_time("root"), expected)
        lookup.assert_called_once_with("nexora-backup-job-root.timer", "NextElapseUSecRealtime")

    def test_schedule_changes_only_selected_root_job_and_preserves_retired_policy(self):
        selected = {**root_job("snapshot"), "id": "one", "calendar": "daily", "retention": {"daily": 7}}
        existing = {"id": "two", "kind": "folder", "calendar": "weekly"}
        current = {"version": 1, "jobs": [selected, existing]}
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
                  patch.object(engine, "load_jobs", return_value={"one": selected}),
                  patch.object(engine, "systemd_property", return_value=None),
                  patch.object(engine, "atomic") as save,
                  patch.object(engine, "jobs_for_running", return_value={}),
                  patch.object(engine, "publish")):
                manual.set_schedule(engine, "one", None, {"daily": 3})
                with self.assertRaisesRegex(ValueError, "cannot be edited"):
                    manual.set_schedule(engine, "two", None)
            self.assertFalse(unit.exists())
        self.assertEqual(save.call_args.args[1]["jobs"], [
            {**selected, "calendar": None, "retention": {"daily": 3}}, existing,
        ])
        self.assertEqual(command.call_args_list[0].args[-3:], ("disable", "--now", unit.name))
        self.assertEqual(manual.units_for({"one": selected}, ["one"], "run"), ["nexora-backup-manual@one.service"])


if __name__ == "__main__":
    unittest.main()
