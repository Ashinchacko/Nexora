"""The sudo entry point can grant only the enrolled owner a new private child."""
from contextlib import nullcontext
import json
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import patch

BASE = Path(__file__).resolve().parents[2] / "deploy"
sys.path.insert(0, str(BASE / "apps"))
sys.path.insert(0, str(BASE / "storage"))
import storage_access

# The trusted installer publishes the same source under this module name.
sys.modules.setdefault("app_mount_access", storage_access)
import app_mount_prepare as prepare


class MountAuthorizationTests(unittest.TestCase):
    def test_opaque_selection_excludes_system_and_unapproved_mounts(self):
        drive = "a" * 64
        rows = [{"target": "/"}, {"target": "/Storage"}, {"target": "/Storage/Photos"}]
        with patch.object(prepare, "candidate", return_value={"id": drive}) as candidate:
            self.assertEqual(prepare.selected_mount(drive, rows, []), {"id": drive})
            self.assertEqual(candidate.call_count, 1)
            self.assertEqual(candidate.call_args.args[0], Path("/Storage/Photos"))
        with patch.object(prepare, "candidate", return_value={"id": drive}):
            with self.assertRaises(prepare.Blocked):
                prepare.selected_mount(drive, rows, ["/Storage"])

    def test_grants_only_a_new_scoped_child_after_validating_caller_and_uuid(self):
        account = SimpleNamespace(pw_name="owner", pw_uid=1200)
        mount = {"path": "/Storage/Photos", "_mount": 42, "_uuid": "filesystem"}
        with (
            patch.object(prepare.os, "geteuid", return_value=0),
            patch.object(prepare, "read_file", return_value=b'{"owner":"owner"}'),
            patch.object(prepare, "account_for", return_value=account),
            patch.object(prepare, "lock", return_value=nullcontext()),
            patch.object(prepare, "run", return_value=json.dumps({"filesystems": []})),
            patch.object(prepare, "selected_mount", return_value=mount),
            patch.object(prepare, "needs_storage_access", return_value=True),
            patch.object(prepare, "mount_identity", side_effect=[("wrong", "/"), ("filesystem", "/")]),
            patch.object(prepare, "grant") as grant,
            patch.dict(prepare.os.environ, {"SUDO_USER": "other", "SUDO_UID": "1400"}),
        ):
            with self.assertRaises(prepare.Blocked):
                prepare.prepare("a" * 64)
            grant.assert_not_called()
            with patch.dict(prepare.os.environ, {"SUDO_USER": "owner", "SUDO_UID": "1200"}):
                with self.assertRaises(prepare.Blocked):
                    prepare.prepare("a" * 64)
                grant.assert_not_called()
                prepare.prepare("a" * 64)
            grant.assert_called_once_with("/Storage/Photos", 42, account, "app-data")
