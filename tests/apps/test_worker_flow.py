"""Exercise the worker end to end with recorded release assets and isolated provider fakes."""
from contextlib import nullcontext
import json
import unittest
from unittest.mock import patch

from test_worker import Fixture, ROOT
from app_common import Blocked, save
import app_runtime as runtime
import immich
import worker


class RuntimeIdentityTest(unittest.TestCase):
    def test_matching_installation_labels_do_not_adopt_another_compose_project(self):
        job_id = "a" * 32
        name = immich.CONTAINERS["immich-server"]
        row = {"Id": "b" * 64, "Names": [name], "Labels": {
            "io.nexora.installation": job_id, "io.nexora.app": "immich",
            "io.podman.compose.project": immich.PROJECT_NAME}}
        with patch.object(runtime, "run", return_value=json.dumps([row])):
            self.assertEqual(runtime.containers(job_id), {name: row["Id"]})
        row["Labels"]["com.docker.compose.project"] = "other-project"
        with patch.object(runtime, "run", return_value=json.dumps([row])):
            with self.assertRaises(runtime.Unmanaged):
                runtime.containers(job_id)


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
        self.stub(runtime, "port_released", return_value=True)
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
        if args[0] == "down":
            self.current = {}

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

    def test_https_lifecycle_waits_for_port_and_keeps_configuration(self):
        self.job["config"] = worker.options(dict(media=self.root["id"], database=self.root["id"],
            timezone="Etc/UTC", ml=True, port=2284, layout=2))
        save(self.worker.job_file, self.job)
        port_check = self.stub(worker.app_ports, "check")
        self.stub(runtime, "verify_binds")
        waiting = self.stub(runtime.time, "sleep")
        url = "https://immich.example.test"
        runtime.access.return_value = url
        self.assertEqual(self.execute()["url"], url)
        original = self.worker.load()
        for _ in range(2):
            runtime.port_released.side_effect = [False, True, True]
            stopped = self.execute("stop")
            self.assertEqual((stopped["state"], stopped["operation"], stopped["url"]), ("stopped", "stop", ""))
            self.assertTrue(waiting.called)
            runtime.port_released.side_effect = None
            self.assertEqual(self.execute("start")["url"], url)
            runtime.port_released.side_effect = [False, True]
            self.assertEqual(self.execute("restart")["url"], url)
            runtime.port_released.side_effect = None
        self.assertEqual(self.calls.count(("pull",)), 1)
        self.assertEqual(self.worker.load()["config"], original["config"])
        self.assertEqual(self.worker.load()["files"], original["files"])
        self.assertTrue(all(call.args[2] == 2284 for call in port_check.call_args_list))

        self.execute("stop")
        runtime.port_released.return_value = False
        self.assertIn("port is still in use", self.worker.status(self.worker.load())["startBlocked"])
        with self.assertRaisesRegex(Blocked, "port is still in use"):
            self.worker.request(dict(action="start", jobId=original["jobId"]))

    def test_delete_removes_only_compose_resources_and_can_restore_original_files(self):
        self.job["config"] = worker.options(dict(media=self.root["id"], database=self.root["id"],
            timezone="Etc/UTC", ml=True, port=2284, layout=2))
        save(self.worker.job_file, self.job)
        self.stub(worker.app_ports, "check")
        self.stub(runtime, "verify_binds")
        disabled = self.stub(runtime, "disable")
        self.assertTrue(self.execute()["canDelete"])
        original = self.worker.load()
        library = self.home / "Applications/Immich/library"
        sample = library / "sample"
        sample.write_text("preserved")
        removed = self.execute("delete")
        self.assertEqual((removed["state"], removed["operation"], removed["url"]), ("deleted", "delete", ""))
        self.assertEqual(self.calls[-2:], [("stop",), ("down",)])
        disabled.assert_called_once_with(self.home)
        self.assertEqual(sample.read_text(), "preserved")
        self.assertFalse(self.worker.load()["registered"])
        restored = self.execute("start")
        self.assertEqual(restored["state"], "access_required")
        self.assertEqual(self.worker.load()["files"], original["files"])
        self.assertEqual(self.worker.load()["config"], original["config"])
        self.assertEqual(self.calls.count(("pull",)), 1)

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
