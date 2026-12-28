"""Exercise the worker end to end with recorded release assets and isolated provider fakes."""
from contextlib import nullcontext
import json
import unittest
from unittest.mock import patch

from test_worker import Fixture, ROOT
from app_common import Blocked, save
import app_runtime as runtime
import app_releases
import app_storage as storage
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

    def test_vectorchord_prerequisite_blocks_upgrade_before_mutations(self):
        release = {"version": "v4.0.1", "notes": "Edited release notes."}
        with patch.object(app_releases, "run", return_value="0.3.1"):
            with self.assertRaisesRegex(Blocked, "VectorChord 0.4"):
                app_releases.verify_database(release, "a" * 64, "/usr/bin/podman")
        with patch.object(app_releases, "run", return_value="1.5.0") as psql:
            app_releases.verify_database(release, "a" * 64, "/usr/bin/podman")
            self.assertIn("SELECT extversion FROM pg_extension WHERE extname = 'vchord'", psql.call_args.args)


class FlowTest(Fixture):
    pulls = [("pull", service) for service in runtime.immich.services(True)]

    def setUp(self):
        super().setUp()
        self.worker.folder.parent.chmod(0o700)
        self.current = {}
        self.calls = []
        self.is_stopped = False
        self.stub(worker, "CATALOG", new=ROOT / "catalog/immich")
        self.stub(worker, "maintenance")
        self.stub(worker, "lock", return_value=nullcontext())
        self.stub(self.worker, "checks", return_value=([], True))
        self.stub(runtime, "prerequisites")
        self.permission_probe = self.stub(worker.app_permissions, "prepare")
        self.stub(runtime, "containers", side_effect=lambda _: self.current)
        self.stub(runtime, "wait_healthy", return_value=self.ids)
        self.stub(runtime, "healthy", return_value=True)
        self.stub(runtime, "stopped", side_effect=lambda _: self.is_stopped)
        self.stub(runtime, "port_released", return_value=True)
        self.stub(runtime, "cleanup_stopped")
        self.stub(runtime, "access", return_value="")
        self.stub(runtime, "enable")
        self.stub(worker, "run")
        self.stub(immich, "download_asset", side_effect=self.asset)
        self.stub(runtime, "compose", side_effect=self.compose)
        self.stub(runtime, "start_stack", side_effect=lambda project, _: self.compose(project, "up", "-d", "--no-recreate"))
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
        self.worker.execute(runtime.work_arguments(self.worker.load()))
        return self.worker.request(dict(action="status"))

    def test_release_to_access_gate_and_lifecycle_without_recreating(self):
        response = self.execute()
        self.assertEqual(self.calls, [("config",), *self.pulls, ("up", "-d", "--no-recreate")])
        self.permission_probe.assert_called_once()
        self.assertEqual(response["state"], "access_required")
        self.assertFalse(response["url"])
        self.assertNotIn((self.worker.project / ".db-password").read_text().strip(), json.dumps(response))
        self.assertEqual(self.execute("stop")["state"], "stopped")
        self.assertEqual(self.execute("start")["state"], "access_required")
        self.assertEqual(self.execute("restart")["state"], "access_required")
        self.assertEqual([call for call in self.calls if call[0] == "pull"], self.pulls)
        self.is_stopped = True
        self.assertEqual(self.worker.status(self.worker.load())["state"], "stopped")

    def test_retry_progress_and_logs_belong_to_a_new_operation(self):
        self.worker.record(self.job, "queued", "queued", "First attempt")
        first = self.worker.load()
        self.worker.record(first, "failed", "release", "Example failure")
        second = self.worker.request(dict(action="retry", jobId=first["jobId"]))
        saved = self.worker.load()
        self.assertEqual(second["jobId"], first["jobId"])
        self.assertNotEqual(second["operationId"], first["operationId"])
        self.assertEqual(second["progress"], {"percent": 0})
        self.assertEqual([entry["stage"] for entry in second["logs"]], ["queued"])
        self.assertNotEqual(saved["unit"], first["unit"])
        command = worker.run.call_args.args
        self.assertIn("--unit=" + runtime.operation_unit(second["operationId"]), command)
        self.assertEqual(command[-3:], ("work", first["jobId"], second["operationId"]))
        with self.assertRaisesRegex(Blocked, "Unexpected job"):
            self.worker.execute(runtime.work_arguments(first))
        archive = self.worker.folder / "operations" / (first["operationId"] + ".json")
        self.assertEqual(json.loads(archive.read_text())["state"], "failed")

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
        self.stub(runtime.time, "sleep")
        url = "https://immich.example.test"
        runtime.access.return_value = url
        self.assertEqual(self.execute()["url"], url)
        original = self.worker.load()
        for _ in range(2):
            runtime.port_released.side_effect = [False, True, True]
            stopped = self.execute("stop")
            self.assertEqual((stopped["state"], stopped["operation"], stopped["url"]), ("stopped", "stop", ""))
            runtime.cleanup_stopped.assert_called_with(original["jobId"], self.ids)
            runtime.port_released.side_effect = None
            self.assertEqual(self.execute("start")["url"], url)
            runtime.port_released.side_effect = [False, True]
            self.assertEqual(self.execute("restart")["url"], url)
            runtime.port_released.side_effect = None
        self.assertEqual([call for call in self.calls if call[0] == "pull"], self.pulls)
        self.assertEqual(self.worker.load()["config"], original["config"])
        self.assertEqual(self.worker.load()["files"], original["files"])
        self.assertTrue(all(call.args[2] == 2284 for call in port_check.call_args_list))

        self.execute("stop")
        runtime.port_released.return_value = False
        self.assertIn("port is busy", self.worker.status(self.worker.load())["startBlocked"])
        queued = self.worker.request(dict(action="start", jobId=original["jobId"]))
        self.assertEqual((queued["state"], queued["operation"]), ("queued", "start"))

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
        self.assertEqual((removed["state"], removed["operation"], removed["url"]), ("deleted", "remove", ""))
        self.assertEqual(self.calls[-2:], [("stop",), ("down",)])
        disabled.assert_called_once_with(self.home)
        self.assertEqual(sample.read_text(), "preserved")
        self.assertFalse(self.worker.load()["registered"])
        registry = worker.app_ports.registry(self.home)
        save(registry, {"version": 1, "ports": {"a" * 32: 2284}})
        runtime.port_released.side_effect = [False]
        accepted = self.worker.request(dict(action="start", jobId=original["jobId"]))
        self.assertEqual((accepted["state"], accepted["operation"]), ("queued", "restore"))
        runtime.port_released.side_effect = None
        restored = self.execute()
        self.assertEqual(worker.app_ports.reservations(registry), {original["jobId"]: 2284})
        self.assertEqual(restored["state"], "access_required")
        self.assertEqual(self.worker.load()["files"], original["files"])
        self.assertEqual(self.worker.load()["config"], original["config"])
        self.assertEqual([call for call in self.calls if call[0] == "pull"], self.pulls)

    def test_installer_repairs_saved_assignment_without_restarting_running_app(self):
        self.job["config"] = worker.options(dict(media=self.root["id"], database=self.root["id"],
            timezone="Etc/UTC", ml=True, port=2284, layout=2))
        save(self.worker.job_file, self.job)
        self.stub(worker.app_ports, "check")
        self.stub(runtime, "verify_binds")
        self.execute()
        path = worker.app_ports.registry(self.home)
        save(path, {"version": 1, "ports": {"a" * 32: 2284}})
        original_calls = list(self.calls)
        self.worker.repair_ports()
        self.assertEqual(worker.app_ports.reservations(path), {self.job["jobId"]: 2284})
        self.assertEqual(self.calls, original_calls)
        runtime.cleanup_stopped.assert_not_called()

    def test_installer_recovers_healthy_stack_after_legacy_dispatch_failure_without_replaying_remove(self):
        self.job["config"] = worker.options(dict(media=self.root["id"], database=self.root["id"],
            timezone="Etc/UTC", ml=True, port=2284, layout=2))
        save(self.worker.job_file, self.job)
        self.stub(worker.app_ports, "check")
        self.stub(worker.app_ports, "available", return_value=False)
        self.stub(runtime, "verify_binds")
        self.stub(runtime, "internal_web_healthy", return_value=True)
        self.execute()
        receipt = self.worker.load() | dict(action="delete", state="failed", stage="queued", unit=runtime.INSTALL,
                                            operationId="e" * 32)
        save(self.worker.job_file, receipt)
        original_calls = list(self.calls)
        self.worker.repair_ports()
        repaired = self.worker.load()
        self.assertEqual((repaired["state"], repaired["registered"], repaired["ids"]),
                         ("access_required", True, receipt["ids"]))
        self.assertEqual(self.calls, original_calls)
        archive = self.worker.folder / "operations" / (receipt["operationId"] + ".json")
        self.assertEqual(json.loads(archive.read_text())["state"], "failed")

    def test_verified_update_recreates_stack_and_preserves_data(self):
        self.job["config"] = worker.options(dict(media=self.root["id"], database=self.root["id"],
            timezone="Etc/UTC", ml=True, port=2284, layout=2))
        save(self.worker.job_file, self.job)
        self.stub(worker.app_ports, "check")
        self.stub(runtime, "verify_binds")
        self.execute()
        original = self.worker.load()
        library = self.home / "Applications/Immich/library"
        sample = library / "sample"
        sample.write_text("preserved")
        release = {"version": "v4.0.1", "notes": "A patch release", "checkedAt": 123,
                   "assets": dict.fromkeys(immich.ASSETS, {})}
        self.stub(app_releases, "get", return_value=release)
        self.stub(app_releases, "run", return_value="0.4.0")
        def asset(candidate):
            return (ROOT / "tests/apps/fixtures/immich-v4.0.0" / candidate).read_text()
        release["assets"] = {name: name for name in immich.ASSETS}
        immich.download_asset.side_effect = asset
        self.stub(app_releases, "pinned_image", side_effect=lambda service, tag, _: f"ghcr.io/immich-app/{service}:{tag}@sha256:" + "f"*64)
        self.stub(runtime, "server_version", return_value=(4, 0, 1))
        self.worker.request(dict(action="update", jobId=original["jobId"], version="v4.0.1", reviewed=True))
        result = self.execute()
        self.assertEqual((result["version"], result["state"], result["operation"]), ("v4.0.1", "access_required", "update"))
        self.assertEqual(self.calls[-4:], [("stop",), ("down",), ("config",), ("up", "-d", "--no-recreate")])
        self.assertEqual(sample.read_text(), "preserved")
        self.assertEqual(self.worker.load()["config"], original["config"])
        self.assertNotIn("upgradeUnconfirmed", self.worker.load())

    def test_permanent_delete_releases_only_the_recorded_installation(self):
        self.job["config"] = worker.options(dict(media=self.root["id"], database=self.root["id"],
            timezone="Etc/UTC", ml=True, port=2284, layout=2))
        save(self.worker.job_file, self.job)
        self.stub(worker.app_ports, "check")
        release_port = self.stub(worker.app_ports, "release")
        self.stub(runtime, "verify_binds")
        self.stub(runtime, "disable")
        remove_startup = self.stub(runtime, "remove_owned_startup")
        self.execute()
        base = self.home / "Applications/Immich"
        unrelated = base.parent / "Other app"
        unrelated.mkdir()
        (unrelated / "data").write_text("keep")
        (base / "library" / "outside").symlink_to(unrelated, target_is_directory=True)
        def run_worker(*args, **_):
            if args[:2] == (runtime.PODMAN, "unshare"):
                project, device, inode, job, mount = args[-5:]
                storage.erase_installation(base, (int(device), int(inode)), {"jobId": job, "mount": mount})
                self.assertEqual(project, str(base))
        worker.run.side_effect = run_worker
        with self.assertRaisesRegex(Blocked, "Type DELETE IMMICH"):
            self.worker.request(dict(action="delete-data", jobId=self.job["jobId"], confirmation="delete"))
        self.worker.request(dict(action="delete-data", jobId=self.job["jobId"], confirmation="DELETE IMMICH"))
        self.assertEqual(self.execute()["state"], "purged")
        self.assertFalse(base.exists())
        self.assertEqual((unrelated / "data").read_text(), "keep")
        release_port.assert_called_once_with(self.home, self.job["jobId"], 2284)
        remove_startup.assert_called_once_with(self.home, self.job["jobId"])
        self.stub(worker.app_ports, "preview", return_value=2284)
        self.stub(worker.app_ports, "reserve", return_value=2284)
        accepted = self.worker.request(dict(action="install", drive=self.root["id"]))
        self.assertNotEqual(accepted["jobId"], self.job["jobId"])
        self.worker.execute(runtime.work_arguments(self.worker.load()))
        self.assertEqual(self.worker.load()["state"], "access_required")
        self.assertEqual((unrelated / "data").read_text(), "keep")

    def test_no_up_after_mount_changes_while_pulling(self):
        def change(project, *args):
            self.calls.append(args)
            if args[0] == "pull":
                self.root["id"] = "b" * 64
        runtime.compose.side_effect = change
        with self.assertRaises(Blocked):
            self.execute()
        self.assertEqual(self.calls, [("config",), *self.pulls])
        self.assertEqual(self.worker.load()["state"], "failed")
        with self.assertRaises(Blocked):
            self.execute("retry")
        self.assertEqual(self.calls, [("config",), *self.pulls])

    def test_autostart_rejects_modified_project(self):
        self.execute()
        with (self.worker.project / "compose.yaml").open("a") as file:
            file.write("# edited")
        with self.assertRaises(Blocked):
            self.worker.execute(["autostart"])
        self.assertEqual(len(self.calls), len(self.pulls) + 2)
        self.assertEqual(self.worker.load()["state"], "failed")

    def test_failed_maintenance_lock_is_recorded(self):
        worker.lock.side_effect = [nullcontext(), Blocked("Busy.")]
        with self.assertRaises(Blocked):
            self.execute()
        self.assertEqual(self.worker.load()["state"], "failed")
        self.assertEqual(self.calls, [])


if __name__ == "__main__":
    unittest.main()
