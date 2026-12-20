"""Backup history and retention fixtures without host snapshots or services."""

import contextlib
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "backup" / "infra"))
import engine
import local_snapshot
import replication


def job(identifier="safe"):
    return {"id": identifier, "kind": "btrfs", "source": "/", "destination": "/backup", "label": "Root",
            "source_identity": {"uuid": "source", "fstype": "btrfs", "fsroot": "/@"},
            "destination_identity": {"uuid": "destination", "fstype": "btrfs", "fsroot": "/"}}


class BackupEngineTest(unittest.TestCase):
    def test_reboot_marks_previous_operation_interrupted(self):
        running = {"id": "old", "status": "running", "action": "run", "boot_id": "previous"}
        saved = {"id": "saved", "status": "succeeded", "action": "run", "finished_at_ms": 30}
        with patch.object(engine, "history", return_value=[running, saved]):
            row, = engine.report_rows({"safe": job()}, "current")
        self.assertEqual(row["latest"]["status"], "interrupted")
        self.assertEqual(row["last_success_ms"], 30)
        self.assertEqual(running["status"], "running")

    def test_manual_success_keeps_last_verified_backup_and_interruption(self):
        running = {"id": "old", "status": "running", "action": "run"}
        saved = {"id": "saved", "status": "succeeded", "action": "run"}
        failures = [{"status": "failed", "action": "run", "id": str(i)} for i in range(15)]
        with tempfile.TemporaryDirectory() as scratch:
            boot_id = Path(scratch) / "boot"
            boot_id.write_text("current", encoding="ascii")
            with (patch.object(engine, "BOOT_ID", boot_id),
                  patch.object(engine, "STATE", Path(scratch)),
                  patch.object(engine, "history", return_value=[running, *failures, saved]),
                  patch.object(engine, "locked", return_value=contextlib.nullcontext(True)),
                  patch.object(engine, "publish_if_available"),
                  patch.object(engine, "runner", return_value=lambda *_: {
                      "verified": True, "artifact": "snapshot-safe", "bytes": 42,
                  })):
                self.assertEqual(engine.run_job({"safe": job()}, "safe", "run", manual=True), 0)
            saved_rows = json.loads((Path(scratch) / "safe.json").read_text())
        self.assertTrue(saved_rows[0]["manual"])
        self.assertEqual(saved_rows[0]["bytes"], 42)
        self.assertEqual(saved_rows[1]["status"], "interrupted")
        self.assertEqual(saved_rows[-1], saved)

    def test_root_only_discovery_and_worker_rejects_retired_jobs(self):
        jobs = [job(), {**job("folder"), "kind": "folder", "source": "/srv"},
                {**job("data"), "source": "/Storage/Media"}, {**job("application"), "kind": "application"}]
        with patch.object(engine, "trusted_json", return_value={"version": 1, "jobs": jobs}):
            self.assertEqual(engine.jobs_for_running(), {"safe": jobs[0]})
        with patch.object(engine, "runner") as runner:
            for blocked in jobs[1:]:
                with self.assertRaisesRegex(ValueError, "system root filesystem"):
                    engine.run_job({blocked["id"]: blocked}, blocked["id"], "run")
            runner.assert_not_called()

    def test_retention_ignores_default_manual_and_foreign_snapshots(self):
        base = {"type": "single", "cleanup": "", "active": "no", "default": "no",
                "userdata": "nexora_job=safe", "date": "2026-12-19 15:00:00"}
        snapshots = [{**base, "number": str(i), **fields} for i, fields in enumerate((
            {}, {"default": "yes"}, {"userdata": "nexora=manual"}, {"userdata": "nexora_job=other"}, {},
        ), start=1)]
        self.assertEqual(local_snapshot.retention_candidates(snapshots, "nexora_job=safe", {"daily": 1}, "5"), ["1"])
        self.assertEqual(local_snapshot.retention_candidates(snapshots, "nexora_job=safe", {}, "5"), [])

    def test_recovery_inventory_records_incomplete_probes_without_secrets(self):
        def probe(args):
            if "--fstab" in args:
                raise replication.ReplicationError("replication_probe_failed")
            return "observed"

        with tempfile.TemporaryDirectory() as scratch, patch.object(replication, "command", side_effect=probe):
            stage = os.open(scratch, os.O_RDONLY | os.O_DIRECTORY)
            try:
                replication.write_recovery_inventory(stage)
            finally:
                os.close(stage)
            artifact = Path(scratch) / "recovery-inventory.json"
            contents = json.loads(artifact.read_text())
            self.assertEqual(artifact.stat().st_mode & 0o777, 0o600)
        self.assertEqual(contents["unavailable"], ["fstab_layout"])
        self.assertEqual(contents["inventory"]["packages"], "observed")


if __name__ == "__main__":
    unittest.main()
