"""Background submission and verification tests with no system storage changes."""

import base64
from contextlib import nullcontext, redirect_stdout
import io
import json
import os
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy/backup"))
import background


IDENTIFIER = "a" * 32


class BackgroundTests(unittest.TestCase):
    def helper(self, boot):
        return SimpleNamespace(
            BOOT=boot, now=lambda: 1000, lock=lambda path: nullcontext(True), ADMISSION="admit", WORK="work",
            run=Mock(return_value=SimpleNamespace(returncode=0, stdout="active")),
            parsed_request=json.loads, Unavailable=RuntimeError,
        )

    def test_durable_submission_is_idempotent_during_active_worker(self):
        request = {"op": "create", "description": "Laptop update", "retention": "normal"}
        encoded = base64.urlsafe_b64encode(json.dumps(request).encode()).decode().rstrip("=")
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            boot = root / "boot"
            boot.write_text("boot-id")
            state, progress = root / "state", root / "progress"
            state.mkdir(mode=0o700)
            progress.mkdir(mode=0o750)
            helper = self.helper(boot)
            with (patch.object(background, "ROOT", os.geteuid()),
                  patch.object(background, "STATE", state), patch.object(background, "PROGRESS", progress),
                  patch.object(background, "account", return_value=(
                      SimpleNamespace(pw_uid=1000, pw_name="owner"), os.getgid())),
                  patch.dict(os.environ, {"SUDO_UID": "1000", "SUDO_USER": "owner"}),
                  patch.object(os, "fchown"), patch.object(background.signal, "signal"),
                  redirect_stdout(io.StringIO()) as output):
                background.submit(helper, IDENTIFIER, encoded)
                helper.lock = lambda path: nullcontext(False)
                background.submit(helper, IDENTIFIER, encoded)
                changed = dict(request, description="Different")
                different = base64.urlsafe_b64encode(json.dumps(changed).encode()).decode().rstrip("=")
                with self.assertRaisesRegex(background.Rejected, "already used"):
                    background.submit(helper, IDENTIFIER, different)
                self.assertEqual(background.read(state / f"{IDENTIFIER}.json")["request"], request)
                public = background.read(progress / f"1000-{IDENTIFIER}.json")
                self.assertNotIn("request", public)
                self.assertEqual(public["status"], "queued")
            helper.run.assert_called_once_with(
                ["/usr/bin/systemctl", "start", "--no-block", background.unit(IDENTIFIER)], timeout=15)
        self.assertEqual([json.loads(line)["job"]["id"] for line in output.getvalue().splitlines()],
                         [IDENTIFIER, IDENTIFIER])

    def test_snapshot_verifies_id_tag_and_read_only_status(self):
        helper = self.helper(None)
        helper.snapper = lambda config, *args: [config, *args]
        header = "number,type,cleanup,userdata,read-only\n"
        tag = f"nexora_request={IDENTIFIER}"
        helper.run.return_value.stdout = header + f'23,single,,"nexora=manual, {tag}",yes\n24,single,timeline,,yes\n'
        background.verify_snapshot(helper, "system", IDENTIFIER, "23")
        helper.run.return_value.stdout = helper.run.return_value.stdout.replace(", ", ",")
        background.verify_snapshot(helper, "system", IDENTIFIER, "23")
        with self.assertRaisesRegex(background.Rejected, "could not be matched"):
            background.verify_snapshot(helper, "system", IDENTIFIER, "24")
        listing = helper.run.return_value.stdout
        helper.run.return_value.stdout = listing.replace(tag, tag + "0")
        with self.assertRaisesRegex(background.Rejected, "could not be matched"):
            background.verify_snapshot(helper, "system", IDENTIFIER, "23")
        helper.run.return_value.stdout = listing
        helper.run.return_value.stdout = helper.run.return_value.stdout.replace('",yes', '",no')
        with self.assertRaisesRegex(background.Rejected, "could not be matched"):
            background.verify_snapshot(helper, "system", IDENTIFIER, "23")

    def test_create_captures_native_result_without_using_the_timeline(self):
        helper = self.helper(None)
        helper.root_config = lambda: "custom_root"
        helper.snapper = lambda config, *args: [config, *args]
        helper.run.side_effect = [
            SimpleNamespace(returncode=0, stdout="42\n"),
            SimpleNamespace(returncode=0, stdout=f"number,type,cleanup,userdata,read-only\n"
                                                f"42,single,number,nexora_request={IDENTIFIER},yes\n"),
            SimpleNamespace(returncode=0, stdout=""),
        ]
        record = {"id": IDENTIFIER, "request": {"description": "Before update", "retention": "important"}}
        stage = Mock()
        background.create_snapshot(helper, record, stage)
        self.assertEqual(record["snapshot_id"], 42)
        self.assertEqual([call.args[0] for call in stage.call_args_list], ["snapshotting", "verifying"])
        command = helper.run.call_args_list[0].args[0]
        self.assertIn("--read-only", command)
        self.assertIn(f"nexora=manual,nexora_request={IDENTIFIER},important=yes", command)

    def test_remote_result_requires_a_verified_artifact(self):
        request = {"op": "run_backup", "job": "replica"}
        record = {"id": IDENTIFIER, "request": request, "bindings": {"replica": "fingerprint"}}
        engine = SimpleNamespace(STATE=None, directory=Mock(), run_job=Mock(return_value=0))
        with (patch.object(background, "job_bindings", return_value=(
                engine, {"replica": {"label": "Destination", "kind": "btrfs"}}, record["bindings"])),
                patch.object(background, "maintenance_guard", return_value=nullcontext())):
            with self.assertRaisesRegex(background.Rejected, "could not be verified"):
                background.registered(self.helper(None), record, Mock())
        self.assertEqual(record["results"], [{"id": "replica", "status": "failed", "error": "verification_failed"}])
        self.assertEqual(engine.run_job.call_args.kwargs["owner"], IDENTIFIER)

    def test_root_replica_uses_system_maintenance_guard(self):
        record = {"id": IDENTIFIER, "request": {"op": "run_backup", "job": "root-replica"},
                  "bindings": {"root-replica": "fingerprint"}}
        engine = SimpleNamespace(STATE=None, directory=Mock(), run_job=Mock(
            side_effect=lambda *args, result_record, **opts: result_record.update(status="succeeded", verified=True) or 0))
        helper = self.helper(None)
        with (patch.object(background, "job_bindings", return_value=(engine, {
                "root-replica": {"label": "System root", "kind": "btrfs"},
        }, record["bindings"])), patch.object(background, "maintenance_guard", return_value=nullcontext()) as guard):
            background.registered(helper, record, Mock())
        guard.assert_called_once_with(helper)
        self.assertEqual(record["results"], [{"id": "root-replica", "status": "succeeded"}])

    def test_obsolete_server_operations_are_hidden(self):
        self.assertFalse(background.is_system_operation({"operation": "run_sources"}))
        self.assertFalse(background.is_system_operation({"operation": "run_backup"}))
        self.assertTrue(background.is_system_operation({"operation": "create"}))
        self.assertTrue(background.is_system_operation({"operation": "run_backup", "scope": "system-root"}))

    def test_reboot_reports_interrupted_without_running_commands(self):
        with tempfile.TemporaryDirectory() as scratch:
            boot = Path(scratch) / "boot"
            boot.write_text("new")
            helper = self.helper(boot)
            record = {"id": IDENTIFIER, "status": "running", "boot_id": "old", "created_at_ms": 50}
            self.assertEqual(background.observed(record, helper)["status"], "interrupted")
            helper.run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
