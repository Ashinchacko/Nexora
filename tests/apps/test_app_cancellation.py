from contextlib import nullcontext
import json
import os
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "apps"))

import app_cancel
import app_runtime
import app_storage
import worker
from app_common import Blocked, CommandFailure, run, save

JOB = "0123456789abcdef" * 2
ROOT = "b" * 64


class InstallCancellationTest(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.home = Path(folder.name)
        self.worker = worker.Worker(self.home, {"owner": "local"})
        self.job = dict(jobId=JOB, config=worker.options(dict(media=ROOT, database=ROOT,
                         timezone="Etc/UTC", ml=False, layout=2)), version="v4.0.0",
                         action="install", registered=False, state="running", stage="pull",
                         updatedAt=1, storagePreparationStarted=False)
        save(self.worker.job_file, self.job)
        self.lock = self.home / "system.lock"
        self.lock.touch()

    def test_persisted_intent_is_visible_and_prevents_replacement(self):
        with patch.object(worker, "run", side_effect=Blocked("Unavailable")):
            result = self.worker.request({"action": "cancel", "jobId": JOB})
        self.assertEqual(result["state"], "cancelling")
        self.assertFalse(result["canCancel"])
        self.assertEqual(app_cancel.intent(self.worker.cancel_file), JOB)
        self.assertEqual(self.worker.request({"action": "status"})["state"], "cancelling")
        with self.assertRaisesRegex(Blocked, "cleanup"):
            self.worker.request({"action": "install", "drive": ROOT})
        with self.assertRaises(Blocked):
            self.worker.request({"action": "cancel", "jobId": "a" * 32})

    def test_durable_cleanup_resumes_after_failure_and_releases_port_once(self):
        save(self.worker.cancel_file, {"jobId": JOB})
        native_lock = worker.lock
        with (patch.object(worker, "lock", side_effect=lambda path, **opts:
                           nullcontext() if opts.get("system") else native_lock(path, **opts)),
              patch.object(app_runtime, "stop_install_worker") as stopped,
              patch.object(app_runtime, "remove_cancelled", side_effect=[Blocked("Wait for Podman."), None]),
              patch.object(worker.app_ports, "release") as release):
            with self.assertRaisesRegex(Blocked, "Wait for Podman"):
                self.worker.resume_cleanup()
            self.assertEqual(self.worker.load()["state"], "cleanup_failed")
            self.assertTrue(self.worker.request({"action": "status"})["canCancel"])
            release.assert_not_called()
            self.worker.resume_cleanup()
            self.worker.resume_cleanup()
            self.assertEqual(stopped.call_args.args[0]["jobId"], JOB)
            release.assert_called_once_with(self.home, JOB, 2283, strict=True)
        self.assertEqual(self.worker.load()["state"], "cancelled")
        self.assertIsNone(app_cancel.intent(self.worker.cancel_file))

    def test_restore_update_or_registered_deployment_cannot_be_purged(self):
        for change in ({"action": "restore"}, {"action": "update"}, {"registered": True}):
            with self.subTest(change=change):
                save(self.worker.job_file, self.job | change)
                with self.assertRaisesRegex(Blocked, "safely"):
                    self.worker.request({"action": "cancel", "jobId": JOB})
                self.assertFalse(self.worker.cancel_file.exists())

    def test_cancel_update_preflight_preserves_registered_deployment(self):
        operation = "e" * 32
        job = self.job | dict(action="update", registered=True, cancelReturnState="ready", operationId=operation)
        save(self.worker.job_file, job)
        native_lock = worker.lock
        with (patch.object(worker, "lock", side_effect=lambda path, **opts:
                           nullcontext() if opts.get("system") else native_lock(path, **opts)),
              patch.object(worker, "run"), patch.object(app_runtime, "stop_install_worker"),
              patch.object(app_runtime, "remove_cancelled") as remove):
            with self.assertRaisesRegex(Blocked, "verified"):
                self.worker.cancel({"jobId": JOB, "operationId": "f" * 32})
            self.worker.cancel({"jobId": JOB, "operationId": operation})
            self.worker.resume_cleanup()
        saved = self.worker.load()
        self.assertEqual((saved["state"], saved["registered"], saved["operationCancelled"]), ("ready", True, True))
        remove.assert_not_called()

    def test_command_failure_preserves_exit_status_and_hides_arbitrary_output(self):
        with self.assertRaises(CommandFailure) as error:
            run(sys.executable, "-c", "import sys; print('Permission denied private-token', file=sys.stderr); sys.exit(125)")
        self.assertEqual(error.exception.status, 125)
        self.assertIn("permission denied", error.exception.diagnostic)
        self.assertNotIn("private-token", error.exception.diagnostic)

    def test_each_fresh_stage_accepts_cancel_and_the_worker_will_not_start(self):
        for stage in ("queued", "requirements", "storage", "directories", "release",
                      "validate", "pull", "start", "health", "access", "autostart"):
            with self.subTest(stage=stage), patch.object(worker, "run"), patch.object(self.worker, "deploy") as deploy:
                save(self.worker.job_file, self.job | {"stage": stage})
                self.assertEqual(self.worker.cancel({"jobId": JOB})["state"], "cancelling")
                self.worker.execute(["work", JOB])
                deploy.assert_not_called()
                app_cancel.clear(self.worker.cancel_file)

    def test_readiness_commit_and_foreign_worker_protection(self):
        save(self.worker.job_file, self.job | {"state": "ready", "registered": True})
        with self.assertRaisesRegex(Blocked, "safely"):
            self.worker.cancel({"jobId": JOB})
        self.assertFalse(self.worker.cancel_file.exists())
        with patch.object(app_runtime, "run", side_effect=["active",
                "{ path=/usr/local/bin/nexora-apps ; argv[]=/usr/local/bin/nexora-apps work another ; }"]) as call:
            with self.assertRaisesRegex(Blocked, "does not match"):
                app_runtime.stop_install_worker({"jobId": JOB})
            self.assertFalse(any(c.args[2] == "stop" for c in call.call_args_list))

    def test_stop_matches_operation_identity_and_targets_only_its_unit(self):
        operation = "a" * 32
        unit = app_runtime.operation_unit(operation)
        job = {"jobId": JOB, "operationId": operation, "unit": unit}
        entry = app_runtime.ENTRY
        with patch.object(app_runtime, "run", side_effect=[
            "active", f"{{ path={entry} ; argv[]={entry} work {JOB} {operation} ; }}", "", "inactive",
        ]) as run:
            app_runtime.stop_install_worker(job)
        self.assertTrue(all(call.args[-1] == unit for call in run.call_args_list))
        self.assertIn((*app_runtime.SYSTEMCTL, "stop", unit), [call.args for call in run.call_args_list])

    def test_only_the_exact_tagged_startup_unit_is_removed(self):
        path = self.home / ".config/systemd/user" / app_runtime.SERVICE
        path.parent.mkdir(parents=True)
        for content in (app_runtime.unit_files()[app_runtime.SERVICE], app_runtime.owned_unit_text("a" * 32)):
            path.write_text(content)
            with patch.object(app_runtime, "disable") as disabled, patch.object(app_runtime, "run"):
                app_runtime.remove_owned_startup(self.home, JOB)
                disabled.assert_not_called()
            self.assertEqual(path.read_text(), content)
        path.write_text(app_runtime.owned_unit_text(JOB))
        with patch.object(app_runtime, "disable") as disabled, patch.object(app_runtime, "run"):
            app_runtime.remove_owned_startup(self.home, JOB)
            disabled.assert_called_once_with(self.home)
        self.assertFalse(path.exists())

    def test_existing_foreign_marker_protects_data_from_deletion(self):
        project = self.home / "Applications" / "Immich"
        project.mkdir(mode=0o700, parents=True)
        save(project / ".nexora-installation", {"jobId": "f" * 32, "mount": ROOT})
        (project / "photos").write_text("existing data")
        fd = os.open(project, os.O_PATH)
        try:
            mount = app_storage.mounted_id(fd)
        finally:
            os.close(fd)
        with patch.object(app_cancel, "run") as eraser:
            with self.assertRaisesRegex(Blocked, "another installation"):
                app_cancel.remove_project(project, mount, self.job, "/usr/bin/podman",
                                          Path(__file__), lambda *_: None)
        eraser.assert_not_called()
        self.assertEqual((project / "photos").read_text(), "existing data")

    def test_removed_marker_only_recovers_verified_empty_original_inode(self):
        project = self.home / "Applications" / "Immich"
        project.mkdir(mode=0o700, parents=True)
        fd = os.open(project, os.O_PATH)
        try:
            mount = app_storage.mounted_id(fd)
            info = os.fstat(fd)
        finally:
            os.close(fd)
        with self.assertRaisesRegex(Blocked, "marker"):
            app_cancel.remove_project(project, mount, self.job, "/usr/bin/podman",
                                      Path(__file__), lambda *_: None)
        self.assertTrue(project.is_dir())
        app_cancel.remove_project(project, mount, self.job | {
            "cancellationStorageWitness": [info.st_dev, info.st_ino]}, "/usr/bin/podman",
            Path(__file__), lambda *_: None)
        self.assertFalse(project.exists())

    def test_cleanup_recovers_interruption_before_ownership_marker_was_written(self):
        project = self.home / "Applications" / "Immich"
        staging = project.parent / (".nexora-immich-" + JOB)
        staging.mkdir(mode=0o700, parents=True)
        marker = staging / ".nexora-installation"
        marker.write_text('{"jobId":')
        marker.chmod(0o600)
        unrelated = project.parent / (".nexora-immich-" + "a" * 32)
        unrelated.mkdir(mode=0o700)
        parent = os.open(project.parent, os.O_PATH)
        try:
            mount = app_storage.mounted_id(parent)
        finally:
            os.close(parent)
        with patch.object(app_cancel, "run") as eraser:
            app_cancel.remove_project(project, mount, self.job, "/usr/bin/podman",
                                      Path(__file__), lambda *_: None)
        eraser.assert_not_called()
        self.assertFalse(staging.exists())
        self.assertTrue(unrelated.exists())

    def test_project_is_published_with_a_marker_without_replacing_existing_data(self):
        parent = self.home / "Applications"
        parent.mkdir(mode=0o700)
        fd = os.open(parent, os.O_PATH)
        try:
            mount = app_storage.mounted_id(fd)
            claim = {"jobId": JOB, "mount": ROOT}
            app_storage.publish_project(fd, mount, "Immich", claim)
            marker = parent / "Immich" / ".nexora-installation"
            self.assertEqual(json.loads(marker.read_text()), claim)
            with self.assertRaises(FileExistsError):
                app_storage.publish_project(fd, mount, "Immich", claim | {"jobId": "a" * 32})
            self.assertEqual(json.loads(marker.read_text()), claim)
        finally:
            os.close(fd)

    def test_cleanup_ignores_resources_without_both_explicit_labels(self):
        labels = {"io.nexora.app": "immich", "io.nexora.installation": JOB}
        entries = [{"Name": "ours", "Labels": labels}, {"Name": "someone-elses", "Labels": {}},
                   {"Name": "wrong-job", "Labels": labels | {"io.nexora.installation": "a" * 32}},
                   {"Name": "wrong-app", "Labels": labels | {"io.nexora.app": "other"}}]
        with patch.object(app_runtime, "run", return_value=json.dumps(entries)):
            self.assertEqual(app_runtime.labelled_resources("volume", JOB), ["ours"])


    def test_container_cleanup_removes_dependents_before_dependencies(self):
        ids = {"immich_postgres": "a" * 64, "immich_redis": "b" * 64,
               "immich_machine_learning": "c" * 64, "immich_server": "d" * 64}
        current = ids.copy()
        removed = []

        def run(*args, **_):
            if args[1] == "inspect":
                return "true"
            if args[1:3] == ("container", "rm"):
                identifier = args[-1]
                removed.append(identifier)
                del current[next(name for name, value in current.items() if value == identifier)]

        with (patch.object(app_runtime, "containers", side_effect=lambda _: current.copy()),
              patch.object(app_runtime, "cancelled_probes", return_value=[]),
              patch.object(app_runtime, "cancelled_pod", return_value=None),
              patch.object(app_runtime, "labelled_resources", return_value=[]),
              patch.object(app_runtime, "run", side_effect=run)):
            app_runtime.remove_cancelled(JOB)
        self.assertEqual(removed, [ids[key] for key in ("immich_server", "immich_machine_learning",
                                                        "immich_redis", "immich_postgres")])

    def test_probe_cleanup_requires_the_exact_temporary_installation_labels(self):
        labels = {"io.nexora.installation": JOB, "io.nexora.temporary": "storage-check"}
        entries = [{"Id": "a" * 64, "Labels": labels},
                   {"Id": "b" * 64, "Labels": {"io.nexora.installation": JOB}},
                   {"Id": "c" * 64, "Labels": labels | {"io.nexora.installation": "f" * 32}}]
        with patch.object(app_runtime, "run", return_value=json.dumps(entries)):
            self.assertEqual(app_runtime.cancelled_probes(JOB), ["a" * 64])


if __name__ == "__main__":
    unittest.main()
