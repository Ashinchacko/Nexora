#!/usr/bin/env python3
"""Exercise fixed snapshot operations without sudo, pacman or Snapper."""
import contextlib
import importlib.machinery
import importlib.util
import io
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

root = pathlib.Path(__file__).resolve().parents[2]
loader = importlib.machinery.SourceFileLoader("backup_jobs", str(root / "deploy/backup/nexora-system-backup"))
module = importlib.util.module_from_spec(importlib.util.spec_from_loader(loader.name, loader))
loader.exec_module(module)


class Operations(unittest.TestCase):
    def test_payload_validation(self):
        for bad in (
            {"op": "rollback"}, {"op": "delete", "ids": [0]}, {"op": "delete", "ids": ["1-3"]},
            {"op": "delete", "ids": [True]}, {"op": "delete", "ids": [4, 4]},
            {"op": "settings", "settings": {"SUBVOLUME": "/home"}},
            {"op": "settings", "settings": {"NUMBER_LIMIT": "201"}},
            {"op": "create", "description": "bad\nvalue", "retention": "normal"},
        ):
            with self.subTest(bad=bad), self.assertRaises(module.Unavailable):
                module.parsed_request(json.dumps(bad).encode())
        request = {"op": "create", "description": "O'Brien — system", "retention": "important"}
        self.assertEqual(module.parsed_request(json.dumps(request).encode()), request)

    def test_creation_uses_fixed_argv_and_cleanup(self):
        for retention, cleanup, userdata in (
            ("normal", "number", "nexora=manual"), ("important", "number", "important=yes"),
            ("permanent", "", "nexora=manual"),
        ):
            with self.subTest(retention=retention), mock.patch.object(module, "root_config", return_value="actual-root"), \
                    mock.patch.object(module.subprocess, "call", return_value=0) as command, \
                    mock.patch.object(module.subprocess, "run"):
                self.assertEqual(module.apply({"op": "create", "description": "-literal", "retention": retention}), 0)
                self.assertEqual(command.call_args.args[0][-10:],
                                 ["actual-root", "create", "--read-only", "--print-number", "--description", "-literal",
                                  "--cleanup-algorithm", cleanup, "--userdata", userdata])

    def test_state_is_private_and_reboot_reconciles(self):
        with tempfile.TemporaryDirectory() as temporary:
            folder = pathlib.Path(temporary)
            status = folder / "job.json"
            boot = folder / "boot"
            boot.write_text("new")
            job = {"id": "a" * 32, "state": "running", "started_at_ms": 1000, "boot_id": "old"}
            module.save(status, job)
            self.assertEqual(status.stat().st_mode & 0o777, 0o600)
            with mock.patch.object(module, "BOOT", boot):
                self.assertEqual(module.reconcile(status, module.load(status))["state"], "interrupted")
            self.assertEqual(module.load(status)["state"], "interrupted")
            self.assertNotIn("exit_status", module.load(status))

    def test_comparison_reports_counts_without_file_paths(self):
        fixture = [sys.executable, "-c", "print('+..... /created\\n-..... /deleted\\nc..... /modified')"]
        with mock.patch.object(module, "snapper", return_value=fixture):
            self.assertEqual(module.comparison("root", 12),
                             "Changes since restore point 12: 1 added, 1 removed, 1 modified.")

    def test_update_pair_and_actual_exit_result(self):
        success = subprocess.CompletedProcess([], 0, stdout="41\n")
        post = subprocess.CompletedProcess([], 0, stdout="42\n")
        for exit_code in (0, 2):
            with self.subTest(exit_code=exit_code), mock.patch.object(module.pathlib.Path, "glob", return_value=[]), \
                    mock.patch.object(module, "root_config", return_value="root"), \
                    mock.patch.object(module, "run", side_effect=[success, post]) as snapshot, \
                    mock.patch.object(module.subprocess, "call", return_value=exit_code) as pacman, \
                    mock.patch.object(module.subprocess, "run"), contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(module.update_with_restore_point(), exit_code)
                pacman.assert_called_once_with(["/usr/bin/pacman", "-Syu"])
                self.assertEqual(snapshot.call_count, 2 if exit_code == 0 else 1)
                if exit_code == 0:
                    self.assertIn("41", snapshot.call_args.args[0])

    def test_update_requires_explicit_confirmation_when_pre_snapshot_failed(self):
        failed = subprocess.CompletedProcess([], 1, stdout="")
        with mock.patch.object(module.pathlib.Path, "glob", return_value=[]), \
                mock.patch.object(module, "root_config", return_value="root"), \
                mock.patch.object(module, "run", return_value=failed), \
                mock.patch.object(module.subprocess, "call") as pacman, \
                mock.patch.object(module.sys, "stdin", io.StringIO("PROCEED\n")), \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(module.update_with_restore_point(), 1)
            pacman.assert_not_called()

    def test_snapper_csv_spacing_preserves_identity_and_read_only_checks(self):
        operation = "a" * 32
        header = "number,type,pre-number,userdata,read-only\n"
        row = f'53,pre,,"nexora=update, operation={operation}",yes\n'
        for record, accepted in (
            (row, True),
            (row.replace(", ", ","), True),
            (row.replace("yes", "no"), False),
            (row.replace(operation, "b" * 32), False),
            (row.replace("53", "54"), False),
            (row.replace("pre", "post"), False),
            (row.replace("nexora=update", "nexora=manual"), False),
        ):
            replies = [subprocess.CompletedProcess([], 0, stdout=data)
                       for data in ("53\n", header + record)]
            with self.subTest(record=record), mock.patch.object(module, "run", side_effect=replies):
                if accepted:
                    self.assertEqual(module.required_update_snapshot("root", "pre", operation), "53")
                else:
                    with self.assertRaises(module.Unavailable):
                        module.required_update_snapshot("root", "pre", operation)

    def test_background_upgrade_requires_a_matching_verified_pre_snapshot(self):
        operation = "a" * 32
        created = subprocess.CompletedProcess([], 0, stdout="41\n")
        mismatched = subprocess.CompletedProcess([], 0, stdout=
            'number,type,pre-number,userdata,read-only\n41,pre,,"nexora=update,operation=other",yes\n')
        with (mock.patch.object(module, "root_config", return_value="root"),
              mock.patch.object(module, "run", side_effect=[created, mismatched]),
              mock.patch.object(module.subprocess, "call") as pacman,
              contextlib.redirect_stdout(io.StringIO())):
            self.assertEqual(module.update_with_required_restore_point(operation), 90)
            pacman.assert_not_called()

    def test_background_upgrade_verifies_post_snapshot_has_the_same_pre_number(self):
        operation = "a" * 32
        header = "number,type,pre-number,userdata,read-only\n"
        pre = f'41,pre,,"nexora=update,operation={operation}",yes\n'
        for pre_number, expected in (("41", 0), ("40", 91)):
            post = f'42,post,{pre_number},"nexora=update, operation={operation}",yes\n'
            replies = [subprocess.CompletedProcess([], 0, stdout=result)
                       for result in ("41\n", header + pre, "42\n", header + pre + post)]
            with (self.subTest(pre_number=pre_number),
                  mock.patch.object(module, "root_config", return_value="root"),
                  mock.patch.object(module, "run", side_effect=replies),
                  mock.patch.object(module.subprocess, "call", return_value=0) as pacman,
                  mock.patch.object(module.subprocess, "run"),
                  contextlib.redirect_stdout(io.StringIO())):
                self.assertEqual(module.update_with_required_restore_point(operation), expected)
                pacman.assert_called_once_with(["/usr/bin/pacman", "-Syu"])


if __name__ == "__main__":
    unittest.main()
