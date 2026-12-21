"""Exercise the worker end to end with recorded release assets and isolated provider fakes."""
from contextlib import nullcontext
import json
import unittest

from test_worker import Fixture, ROOT
from app_common import Blocked, save
import app_runtime as runtime
import immich
import worker


class FlowTest(Fixture):
    def setUp(self):
        super().setUp()
        self.current = {}
        self.calls = []
        self.is_stopped = False
        self.stub(worker, "CATALOG", new=ROOT / "catalog/immich")
        self.stub(worker, "maintenance")
        self.stub(worker, "lock", return_value=nullcontext())
        self.stub(self.worker, "checks", return_value=([], True))
        self.stub(runtime, "prerequisites")
        self.stub(runtime, "containers", side_effect=lambda _: self.current)
        self.stub(runtime, "wait_healthy", return_value=self.ids)
        self.stub(runtime, "healthy", return_value=True)
        self.stub(runtime, "stopped", side_effect=lambda _: self.is_stopped)
        self.stub(runtime, "access", return_value="")
        self.stub(runtime, "enable")
        self.stub(worker, "run")
        self.stub(immich, "download_asset", side_effect=self.asset)
        self.stub(runtime, "compose", side_effect=self.compose)
        save(self.worker.job_file, self.job)

    def asset(self, asset):
        path = ROOT / "tests/apps/fixtures/immich-v4.0.0" / asset["url"].rsplit("/", 1)[-1]
        return immich.verify_asset(asset, path.read_bytes())

    def compose(self, project, *args):
        self.calls.append(args)
        if args[0] == "up":
            self.current = self.ids
            self.is_stopped = False
        if args[0] == "stop":
            self.is_stopped = True

    def execute(self, action=None):
        if action:
            self.worker.request(dict(action=action, jobId=self.job["jobId"]))
        self.worker.execute(["work", self.job["jobId"]])
        return self.worker.request(dict(action="status"))

    def test_release_to_access_gate_and_lifecycle_without_recreating(self):
        response = self.execute()
        self.assertEqual(self.calls, [("config",), ("pull",), ("up", "-d", "--no-recreate")])
        self.assertEqual(response["state"], "access_required")
        self.assertFalse(response["url"])
        self.assertNotIn((self.worker.project / ".db-password").read_text().strip(), json.dumps(response))
        self.assertEqual(self.execute("stop")["state"], "stopped")
        self.assertEqual(self.execute("start")["state"], "access_required")
        self.assertEqual(self.execute("restart")["state"], "access_required")
        self.assertEqual(self.calls.count(("pull",)), 1)
        self.is_stopped = True
        self.assertEqual(self.worker.status(self.worker.load())["state"], "stopped")

    def test_existing_backup_fields_do_not_change_deployment_or_touch_archives(self):
        dump = self.home / "private-record.sql.gz"
        dump.write_bytes(b"existing archive")
        self.job["config"] = self.job["config"] | dict(backup="x", backupEnabled=True)
        save(self.worker.job_file, self.job)
        reply = self.execute()
        self.assertEqual(reply["state"], "access_required")
        self.assertNotIn("backup", reply["config"])
        self.assertEqual(dump.read_bytes(), b"existing archive")

    def test_one_drive_job_uses_new_layout_and_waits_for_private_access(self):
        self.job["config"] = worker.options(dict(media=self.root["id"], database=self.root["id"],
            timezone="Etc/UTC", ml=True, port=2284, layout=2))
        save(self.worker.job_file, self.job)
        self.stub(worker.app_ports, "check")
        verified = self.stub(runtime, "verify_binds")
        local = self.execute()
        self.assertEqual(local["state"], "access_required")
        self.assertEqual(local["config"]["port"], 2284)
        paths = verified.call_args.args[2]
        base = self.home / "Applications/Immich"
        self.assertEqual(paths["config"], base / "config")
        self.assertEqual(paths["media"], base / "library")
        self.assertEqual(paths["database"], base / "database")
        self.assertTrue((paths["config"] / ".env").is_file())
        self.assertNotIn((paths["config"] / ".db-password").read_text().strip(), json.dumps(local))
        runtime.access.return_value = "https://immich.example.test"
        self.assertEqual(self.worker.status(self.worker.load())["state"], "ready")

    def test_no_up_after_mount_changes_while_pulling(self):
        def change(project, *args):
            self.calls.append(args)
            if args[0] == "pull":
                self.root["id"] = "b" * 64
        runtime.compose.side_effect = change
        with self.assertRaises(Blocked):
            self.execute()
        self.assertEqual(self.calls, [("config",), ("pull",)])
        self.assertEqual(self.worker.load()["state"], "failed")
        with self.assertRaises(Blocked):
            self.execute("retry")
        self.assertEqual(self.calls, [("config",), ("pull",)])

    def test_autostart_rejects_modified_project(self):
        self.execute()
        with (self.worker.project / "compose.yaml").open("a") as file:
            file.write("# edited")
        with self.assertRaises(Blocked):
            self.worker.execute(["autostart"])
        self.assertEqual(len(self.calls), 3)
        self.assertEqual(self.worker.load()["state"], "failed")

    def test_failed_maintenance_lock_is_recorded(self):
        worker.lock.side_effect = [nullcontext(), Blocked("Busy.")]
        with self.assertRaises(Blocked):
            self.execute()
        self.assertEqual(self.worker.load()["state"], "failed")
        self.assertEqual(self.calls, [])


if __name__ == "__main__":
    unittest.main()
