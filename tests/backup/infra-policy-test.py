#!/usr/bin/env python3
"""Exercise independent backup setup without modifying mounts or systemd."""
import contextlib
import importlib.util
import io
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

root = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("backup_policy", root / "deploy/backup/infra/policy.py")
policy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(policy)


def identity(uuid, kind="btrfs", fsroot="/"):
    return {"uuid": uuid, "fstype": kind, "fsroot": fsroot}


def fixture_mount(mount, uuid, kind="btrfs", *, readonly=False, fsroot="/"):
    return {"mount": str(mount), "identity": identity(uuid, kind, fsroot), "read_only": readonly}


class PolicyTests(unittest.TestCase):
    def test_inventory_preserves_subvolumes_rejects_efi_and_reports_readonly(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            fixtures = [
                {"target": str(root / "archive"), "fstype": "btrfs", "uuid": "x-123", "fsroot": "/@arch", "options": "ro,nosuid"},
                {"target": str(root / "general"), "fstype": "btrfs", "uuid": "X-123", "fsroot": "/@data", "options": "rw,nosuid"},
                {"target": str(root / "efi"), "fstype": "vfat", "uuid": "x-159", "fsroot": "/", "options": "rw,nosuid"},
            ]
            entries = policy.inventory(fixtures)
            self.assertEqual([row["identity"]["fsroot"] for row in entries], ["/@arch", "/@data"])
            self.assertTrue(entries[0]["read_only"])
            self.assertFalse(entries[1]["read_only"])
            self.assertEqual(entries[0]["identity"]["uuid"], entries[1]["identity"]["uuid"])

    def test_rejects_symlink_same_filesystem_and_non_top_level_replication_mount(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            source, destination = root / "source", root / "target"
            source.mkdir()
            destination.mkdir()
            alias = root / "alias"
            alias.symlink_to(source)
            with self.assertRaises(policy.PolicyError):
                policy.path_text(str(alias))
            src = fixture_mount(source, "uuid-a", fsroot="/@")
            with self.assertRaises(policy.PolicyError):
                policy.validate_paths("btrfs", str(source), str(destination), [src, fixture_mount(destination, "uuid-a")], [])
            with self.assertRaises(policy.PolicyError):
                policy.validate_paths("btrfs", str(source), str(destination),
                                      [src, fixture_mount(destination, "uuid-b", fsroot="/@backup")], [])
            dst = fixture_mount(destination, "uuid-b")
            self.assertEqual(policy.validate_paths("btrfs", str(source), str(destination), [src, dst], []), (src, dst))

    def test_folder_overlap_refused_same_source_and_destination(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            source, destination = root / "source", root / "target"
            source.mkdir()
            (source / "child").mkdir()
            destination.mkdir()
            mounts = [fixture_mount(source, "uuid-a", "ext4"), fixture_mount(destination, "uuid-b", "ext4")]
            existing = {"kind": "folder", "source": str(source), "destination": str(destination),
                        "source_identity": identity("uuid-a", "ext4")}
            with self.assertRaisesRegex(policy.PolicyError, "overlapping"):
                policy.validate_paths("folder", str(source / "child"), str(destination), mounts, [existing])
            self.assertEqual(policy.validate_paths("folder", str(source / "child"), str(destination), mounts, [])[0], mounts[0])

    def test_managed_local_snapshot_requires_disabled_native_timeline(self):
        listing = "config,subvolume\nsystem,/\n"
        settings = "key,value\nSUBVOLUME,/\nFSTYPE,btrfs\nTIMELINE_CREATE,no\n"
        with patch.object(policy, "checked_call", side_effect=[listing, settings]) as command:
            policy.confirm_snapshot_configuration("/", command)
            self.assertEqual(command.call_count, 2)
        with patch.object(policy, "checked_call", side_effect=[listing, settings.replace(",no", ",yes")]) as command:
            with self.assertRaisesRegex(policy.PolicyError, "shared timeline"):
                policy.confirm_snapshot_configuration("/", command)

    def test_templates_skip_and_preserve_existing_policy(self):
        installed = {"version": 1, "jobs": []}
        with patch.object(policy, "read_mounts") as mounts, contextlib.redirect_stdout(io.StringIO()):
            self.assertIs(policy.plan(installed), installed)
            mounts.assert_not_called()
        with patch.object(policy, "read_mounts", return_value=[]), patch("builtins.input", return_value="6"), \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertIsNone(policy.plan(None))
        self.assertEqual(policy.TEMPLATES["1"][1], {"daily": 7, "weekly": 4, "monthly": 2})
        self.assertEqual(policy.TEMPLATES["2"][1], {"daily": 3, "weekly": 2, "monthly": 0})
        self.assertEqual(policy.TEMPLATES["3"][1], {"daily": 14, "weekly": 8, "monthly": 6})
        self.assertIsNone(policy.schedule("5", "folder"))

    def test_rejects_unit_injection_and_never_replaces_old_file(self):
        with patch.object(policy, "checked_call") as checked:
            for value in ("daily\nExecStart=/bin/false", "%h", "daily#"):
                with self.assertRaises(policy.PolicyError):
                    policy.calendar_value(value, checked)
            checked.assert_not_called()
            self.assertEqual(policy.calendar_value("daily", checked), "daily")
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "backup.json"
            policy.publish_new(path, b"original", 0o600)
            with self.assertRaises(FileExistsError):
                policy.publish_new(path, b"replacement", 0o600)
            self.assertEqual(path.read_bytes(), b"original")
            self.assertEqual(os.stat(path).st_mode & 0o777, 0o600)


if __name__ == "__main__":
    unittest.main()
