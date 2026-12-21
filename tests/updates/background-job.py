#!/usr/bin/env python3
"""Test the persistent upgrade protocol with a simulated interactive program."""

import base64
import importlib.util
import pathlib
import sys
import tempfile
import threading
import unittest
from types import SimpleNamespace
from unittest import mock

sys.dont_write_bytecode = True
ROOT = pathlib.Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("update_worker", ROOT / "deploy/updates/background_upgrade.py")
worker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(worker)

IDENTIFIER = "a" * 32


class PersistentUpgradeTest(unittest.TestCase):
    def test_explicit_answers_and_invalid_input(self):
        def encode(text):
            return base64.urlsafe_b64encode(text.encode()).decode().rstrip("=")

        self.assertEqual(worker.decoded_answer(encode("n"), {"kind": "choice"}), "n")
        self.assertEqual(worker.decoded_answer(encode("1-4 ^2"), {"kind": "selection"}), "1-4 ^2")
        self.assertEqual(worker.decoded_answer(encode(" "), {"kind": "selection"}), "")
        with self.assertRaises(worker.Rejected):
            worker.decoded_answer(encode("y\nquit"), {"kind": "choice"})

    def test_interactive_child_waits_for_the_matching_response(self):
        child = "print(':: Proceed with installation? [Y/n] ', end='', flush=True); raise SystemExit(0 if input() == 'y' else 2)"
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(worker, "STATE", pathlib.Path(tmp)):
            ready = threading.Event()
            result = {}
            job = {"id": IDENTIFIER, "state": "running", "uid": 1000, "prompt": None, "logs": []}

            def persist(value, _group):
                if value["prompt"]:
                    ready.set()

            def invoke():
                try:
                    result["status"] = worker.invoke([sys.executable, "-c", child], job, 0,
                                                     SimpleNamespace(observed_stage=lambda _: None))
                except Exception as failure:
                    result["error"] = failure

            with (mock.patch.object(worker, "persist", side_effect=persist),
                  mock.patch.object(worker, "authorized", return_value=(SimpleNamespace(pw_uid=1000), 0)),
                  mock.patch.object(worker, "trusted_directory"),
                  mock.patch.object(worker, "read", return_value=job),
                  mock.patch.object(worker, "lookup", return_value=job)):
                thread = threading.Thread(target=invoke, daemon=True)
                thread.start()
                self.assertTrue(ready.wait(5))
                self.assertTrue(thread.is_alive())
                with self.assertRaises(worker.Rejected):
                    worker.respond(IDENTIFIER, "b" * 32, "eQ", None)
                worker.respond(IDENTIFIER, job["prompt"]["id"], "eQ", None)
                thread.join(5)
                self.assertEqual(result, {"status": 0})
                self.assertIsNone(job["prompt"])

    def test_duplicate_submission_returns_existing_job(self):
        expected = {"id": IDENTIFIER, "state": "running", "uid": 1000, "mode": "snapshot"}
        with (mock.patch.object(worker, "authorized", return_value=(SimpleNamespace(pw_uid=1000), 0)),
              mock.patch.object(worker, "trusted_directory"),
              mock.patch.object(worker, "read", return_value=expected),
              mock.patch.object(worker, "lookup", return_value=expected)):
            helper = mock.Mock()
            self.assertEqual(worker.submit(IDENTIFIER, "snapshot", helper), expected)
            with self.assertRaises(worker.Rejected):
                worker.submit(IDENTIFIER, "plain", helper)
            helper.command.assert_not_called()

    def test_job_from_a_reboot_keeps_no_prompt(self):
        boot = mock.Mock()
        boot.read_text.return_value = "new-boot"
        helper = SimpleNamespace(BOOT_ID=boot, timestamp=lambda: 50)
        original = {"state": "running", "boot_id": "old-boot", "prompt": {"id": IDENTIFIER}}
        self.assertEqual(worker.reconcile(original, helper),
                         {**original, "state": "interrupted", "prompt": None, "error": "server_rebooted",
                          "completed_at_ms": 50})


if __name__ == "__main__":
    unittest.main()
