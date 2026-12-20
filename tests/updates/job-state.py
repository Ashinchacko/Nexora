#!/usr/bin/env python3
"""Exercise the upgrade wrapper without tmux, sudo, or package-manager activity."""

import contextlib
import importlib.machinery
import importlib.util
import io
import json
import os
import pathlib
import pty
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.dont_write_bytecode = True
loader = importlib.machinery.SourceFileLoader(
    "nexora_system_update", str(ROOT / "deploy/updates/nexora-system-update")
)
spec = importlib.util.spec_from_loader(loader.name, loader)
updates = importlib.util.module_from_spec(spec)
loader.exec_module(updates)


def job(index=1, state="starting"):
    identifier = f"{index:032x}"
    return {"id": identifier, "user": "test", "server": "fixture",
            "session": f"nexora-update-{identifier}", "boot_id": "boot-a",
            "started_at_ms": 1_000, "state": state}


@contextlib.contextmanager
def held(_path):
    yield True


class JobState(unittest.TestCase):
    def test_only_known_terminal_stages_are_reported(self):
        examples = {
            "[sudo] password for fixture:": "awaiting_sudo",
            ":: Synchronizing package databases...": "synchronizing",
            "resolving dependencies...": "resolving",
            ":: Proceed with installation? [Y/n]": "awaiting_confirmation",
            ":: Retrieving packages...": "downloading",
            "(12/30) checking keys in keyring": "verifying_signatures",
            "(30/30) checking package integrity": "checking_integrity",
            ":: Processing package changes...": "installing",
            ":: Running post-transaction hooks...": "running_hooks",
        }
        for text, expected in examples.items():
            self.assertEqual(updates.observed_stage([text]), expected)
        self.assertEqual(updates.observed_stage(list(examples)), "running_hooks")
        self.assertIsNone(updates.observed_stage(["Unrecognized output"]))

    def test_reconciliation(self):
        self.assertEqual(updates.reconcile([job()], "boot-a", False, 2_000)[0]["state"], "starting")
        self.assertEqual(updates.reconcile([job()], "boot-a", False, 16_000)[0]["state"], "unknown")
        self.assertEqual(updates.reconcile([job()], "boot-b", True, 2_000)[0]["state"], "interrupted")
        missed_exit = updates.reconcile([job(state="running")], "boot-a", False, 2_000)[0]
        self.assertEqual(missed_exit["state"], "unknown")
        self.assertNotIn("exit_status", missed_exit)
        final = dict(job(state="failed"), exit_status=4)
        self.assertEqual(updates.reconcile([final], "boot-b", False, 2_000), [final])

    def test_history_and_private_atomic_file(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "jobs.json"
            jobs = [job(i, "succeeded") for i in range(19)]
            updates.save_jobs(path, jobs)
            self.assertEqual(updates.load_jobs(path), jobs[:updates.HISTORY_SIZE])
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertEqual(list(path.parent.iterdir()), [path])
            path.chmod(0o644)
            with self.assertRaisesRegex(updates.Blocked, "unsafe_job_history"):
                updates.load_jobs(path)

    def test_record_actual_result_and_fixed_command(self):
        for actual, state, status in ((0, "succeeded", 0), (12, "failed", 12), (-15, "interrupted", 143)):
            with self.subTest(actual=actual), tempfile.TemporaryDirectory() as directory:
                path = pathlib.Path(directory) / "jobs.json"
                initial = job()
                updates.save_jobs(path, [initial])
                with mock.patch.object(updates, "locked", held), mock.patch.object(updates, "check_machine"), \
                        mock.patch.object(updates.subprocess, "call", return_value=actual) as command, \
                        contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(updates.worker(path, "boot-a", initial["id"]), 0 if actual == 0 else 1)
                command.assert_called_once_with(["/usr/bin/sudo", "--", "/usr/bin/pacman", "-Syu"])
                finished = updates.load_jobs(path)[0]
                self.assertEqual(finished["state"], state)
                self.assertEqual(finished["exit_status"], status)
                self.assertGreater(finished["completed_at_ms"], initial["started_at_ms"])

    def test_lock_conflict_prevents_upgrade(self):
        @contextlib.contextmanager
        def occupied(_path):
            yield False

        with mock.patch.object(updates, "locked", occupied), mock.patch.object(updates.subprocess, "call") as command:
            self.assertEqual(updates.worker(None, "boot-a", job()["id"]), 1)
            command.assert_not_called()

    def test_restore_point_uses_only_fixed_backup_upgrade_entry(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "jobs.json"
            job_info = job()
            updates.save_jobs(path, [job_info])
            with mock.patch.object(updates, "locked", held), mock.patch.object(updates, "check_machine"), \
                    mock.patch.object(updates.subprocess, "call", return_value=0) as command, \
                    contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(updates.worker(path, "boot-a", job_info["id"], restore=True), 0)
            command.assert_called_once_with(
                ["/usr/bin/sudo", "--", "/usr/local/libexec/nexora-system-backup", "_update"]
            )
            self.assertEqual(updates.inhibitor_arguments(job_info["id"], restore=True)[-1], "restore-point")

    def test_losing_boot_identity_prevents_upgrade(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "jobs.json"
            updates.save_jobs(path, [job()])
            with mock.patch.object(updates, "locked", held), mock.patch.object(updates.subprocess, "call") as command:
                self.assertEqual(updates.worker(path, "boot-b", job()["id"]), 1)
                command.assert_not_called()

    def test_only_public_verbs_and_safe_worker_id(self):
        with contextlib.redirect_stderr(io.StringIO()), mock.patch.object(updates.subprocess, "call") as command:
            self.assertEqual(updates.main(["start", "--noconfirm"]), 2)
            self.assertEqual(updates.main(["_run", "foo;bar"]), 2)
            self.assertEqual(updates.main(["install"]), 2)
            command.assert_not_called()

    def test_start_recovers_original_active_job(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "jobs.json"
            original = job(state="running")
            updates.save_jobs(path, [original])
            with mock.patch.object(updates, "locked", held), mock.patch.object(updates, "lock_held", return_value=True), \
                    mock.patch.object(updates, "prerequisites") as prerequisites, \
                    contextlib.redirect_stdout(io.StringIO()) as output:
                updates.start(None, path, "boot-a")
                prerequisites.assert_not_called()
            self.assertEqual(json.loads(output.getvalue()), {"active": original, "busy": True, "history": []})

    def test_package_lock_remains_and_blocks(self):
        with tempfile.TemporaryDirectory() as directory:
            lock = pathlib.Path(directory) / "db.lck"
            lock.write_text("fixture", encoding="ascii")
            with mock.patch.object(updates, "PACMAN_LOCK", lock):
                with self.assertRaisesRegex(updates.Blocked, "package_manager_busy"):
                    updates.check_machine()
            self.assertEqual(lock.read_text(encoding="ascii"), "fixture")

    def test_busy_package_status_preserves_completed_history(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "jobs.json"
            completed = job(state="succeeded")
            updates.save_jobs(path, [completed])
            with mock.patch.object(updates, "locked", held), \
                    mock.patch.object(updates, "package_manager_busy", return_value=True), \
                    contextlib.redirect_stdout(io.StringIO()) as output:
                updates.status(None, path, "boot-a")
            self.assertEqual(json.loads(output.getvalue()), {"active": None, "busy": True,
                                                            "history": [completed], "error": "package_manager_busy"})

    def test_reboot_reconciliation_persists_without_inventing_an_exit_status(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "jobs.json"
            updates.save_jobs(path, [job(state="running")])
            with mock.patch.object(updates, "locked", held):
                jobs, busy = updates.current_jobs(path, "boot-b")
            self.assertFalse(busy)
            self.assertEqual(updates.load_jobs(path), jobs)
            self.assertEqual(jobs[0]["state"], "interrupted")
            self.assertNotIn("exit_status", jobs[0])

    @unittest.skipUnless(shutil.which("tmux"), "tmux unavailable")
    def test_detaching_the_client_keeps_interactive_worker_alive(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory)
            socket_path = path / "tmux.sock"
            tmux = [shutil.which("tmux"), "-S", str(socket_path), "-f", "/dev/null"]
            server = subprocess.Popen([*tmux, "-D"], stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
            self.addCleanup(server.stderr.close)
            try:
                for _ in range(50):
                    if socket_path.is_socket():
                        break
                    time.sleep(0.05)
                script = (
                    "from pathlib import Path; import sys; "
                    "Path(sys.argv[1]).write_text('waiting'); "
                    "response = input('Approve fixture? '); "
                    "Path(sys.argv[1]).write_text(response)"
                )
                result = path / "state"
                subprocess.run([*tmux, "-N", "new-session", "-d", "-s", "nexora-update-fixture",
                                sys.executable, "-c", script, str(result)], check=True)
                for _ in range(50):
                    if result.exists():
                        break
                    time.sleep(0.05)
                self.assertTrue(result.exists(), "interactive fixture worker never started")
                master, slave = pty.openpty()
                try:
                    attach = subprocess.Popen([*tmux, "-N", "attach-session", "-t", "=nexora-update-fixture"],
                                              stdin=slave, stdout=slave, stderr=slave,
                                              env={**os.environ, "TERM": "xterm-256color"})
                    try:
                        for _ in range(50):
                            clients = subprocess.check_output([*tmux, "-N", "list-clients"], text=True)
                            if clients.strip():
                                break
                            time.sleep(0.05)
                        else:
                            self.fail("fixture client never attached")
                    finally:
                        attach.terminate()
                        attach.wait(timeout=5)
                    self.assertEqual(result.read_text(), "waiting")
                    subprocess.run([*tmux, "-N", "send-keys", "-t", "nexora-update-fixture", "yes", "Enter"],
                                   check=True)
                    for _ in range(50):
                        if result.read_text() == "yes":
                            break
                        time.sleep(0.05)
                    self.assertEqual(result.read_text(), "yes")
                finally:
                    os.close(master)
                    os.close(slave)
            finally:
                server.terminate()
                server.wait(timeout=5)


if __name__ == "__main__":
    unittest.main()
