#!/usr/bin/env python3
"""Exercise root-only backup setup without modifying mounts or systemd."""
from contextlib import nullcontext, redirect_stdout, redirect_stderr
import io
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import call, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "backup" / "infra"))
import engine
import policy


def identity(uuid, kind="btrfs", fsroot="/"):
    return {"uuid": uuid, "fstype": kind, "fsroot": fsroot}


def fixture_mount(mount, uuid, kind="btrfs", *, readonly=False, fsroot="/"):
    return {"mount": str(mount), "identity": identity(uuid, kind, fsroot), "read_only": readonly}


def root_job(name="root"):
    return {"id": name, "kind": "btrfs", "source": "/", "destination": "/target",
            "source_identity": identity("uuid-a", fsroot="/@"), "destination_identity": identity("uuid-b"), "calendar": "daily"}


class PolicyTests(unittest.TestCase):
    def test_inventory_preserves_subvolumes_rejects_non_btrfs_and_reports_readonly(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            fixtures = [
                {"target": str(root / "archive"), "fstype": "btrfs", "uuid": "x-123", "fsroot": "/@arch", "options": "ro,nosuid"},
                {"target": str(root / "general"), "fstype": "btrfs", "uuid": "X-123", "fsroot": "/@data", "options": "rw,nosuid"},
                {"target": str(root / "data"), "fstype": "ext4", "uuid": "x-159", "fsroot": "/", "options": "rw,nosuid"},
            ]
            entries = policy.inventory(fixtures)
            self.assertEqual([row["identity"]["fsroot"] for row in entries], ["/@arch", "/@data"])
            self.assertTrue(entries[0]["read_only"])
            self.assertFalse(entries[1]["read_only"])
            self.assertEqual(entries[0]["identity"]["uuid"], entries[1]["identity"]["uuid"])

    def test_root_replication_rejects_other_sources_and_unsafe_destinations(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            destination = root / "target"
            destination.mkdir()
            alias = root / "alias"
            alias.symlink_to(destination)
            src = fixture_mount("/", "uuid-a", fsroot="/@")
            good = fixture_mount(destination, "uuid-b")
            with self.assertRaises(policy.PolicyError):
                policy.validate_destination(str(alias), [src, good], [])
            with self.assertRaises(policy.PolicyError):
                policy.validate_destination(str(destination), [fixture_mount("/data", "uuid-a"), good], [])
            for invalid in (
                fixture_mount(destination, "uuid-a"),
                fixture_mount(destination, "uuid-b", "ext4"),
                fixture_mount(destination, "uuid-b", fsroot="/@backup"),
                fixture_mount(destination, "uuid-b", readonly=True),
            ):
                with self.subTest(invalid=invalid), self.assertRaises(policy.PolicyError):
                    policy.validate_destination(str(destination), [src, invalid], [])
            with self.assertRaisesRegex(policy.PolicyError, "already referenced"):
                policy.validate_destination(str(destination), [src, good], [
                    {"id": "retired-folder", "kind": "folder", "destination_identity": identity("uuid-b")},
                ])
            self.assertEqual(policy.validate_destination(str(destination), [src, good], []), (src, good))

    def test_existing_root_replica_and_declined_setup_preserve_policy(self):
        legacy = {"id": "retired", "kind": "folder", "source": "/srv"}
        for present in ({"version": 1, "jobs": [root_job(), legacy]}, {"version": 1, "jobs": [legacy]}):
            with (patch.object(policy, "read_mounts") as mounts,
                  patch.object(policy, "confirm", return_value=False),
                  redirect_stdout(io.StringIO())):
                policy.configure(present)
                mounts.assert_not_called()
        with patch("builtins.input", return_value=""), redirect_stdout(io.StringIO()):
            self.assertIsNone(policy.schedule())

    def test_only_exact_nexora_legacy_timers_are_retired_after_consent(self):
        legacy = {"id": "legacy", "kind": "folder", "source": "/srv", "calendar": "weekly"}
        overridden = {**legacy, "id": "custom"}
        retired = {**legacy, "id": "retired"}
        existing = {"version": 1, "jobs": [root_job(), legacy, overridden, retired]}
        with tempfile.TemporaryDirectory() as directory:
            units = Path(directory)
            legacy_unit = units / "nexora-backup-job-legacy.timer"
            custom_unit = units / "nexora-backup-job-custom.timer"
            root_unit = units / "nexora-backup-job-root.timer"
            retired_unit = units / "nexora-backup-job-retired.timer"
            legacy_unit.write_bytes(policy.timer_text("legacy", "weekly"))
            custom_unit.write_bytes(policy.timer_text("custom", "weekly"))
            root_unit.write_bytes(policy.timer_text("root", "daily"))
            retired_unit.write_bytes(policy.timer_text("retired", "weekly"))

            def systemctl(*args):
                if args[1] == "show":
                    fragment = units / args[-1]
                    override = "/etc/custom.conf" if fragment == custom_unit else ""
                    state = "ActiveState=inactive\nUnitFileState=disabled\n" if fragment == retired_unit else ""
                    return f"FragmentPath={fragment}\nDropInPaths={override}\n{state}"
                return ""

            for approve in (False, True):
                with (
                    patch.object(policy, "UNITS", units),
                    patch.object(policy, "protected_file", side_effect=lambda path: path.stat()),
                    patch.object(policy, "read_policy", return_value=existing),
                    patch.object(policy, "policy_lock", return_value=nullcontext()),
                    patch.object(engine, "locked", return_value=nullcontext(True)),
                    patch.object(policy, "checked_call", side_effect=systemctl) as command,
                    patch.object(policy, "confirm", return_value=approve),
                    redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()),
                ):
                    policy.retire_legacy_timers(existing)
                disables = [entry for entry in command.call_args_list if entry.args[1] == "disable"]
                self.assertEqual(disables, [call("/usr/bin/systemctl", "disable", "--now", legacy_unit.name)] if approve else [])
            self.assertEqual(legacy_unit.read_bytes(), policy.timer_text("legacy", "weekly"))
            self.assertEqual(custom_unit.read_bytes(), policy.timer_text("custom", "weekly"))
            self.assertEqual(root_unit.read_bytes(), policy.timer_text("root", "daily"))
            self.assertEqual(retired_unit.read_bytes(), policy.timer_text("retired", "weekly"))

    def test_initial_jobs_ignore_legacy_marker_entries(self):
        current = {"version": 1, "jobs": [
            root_job(), {"id": "retired", "kind": "folder", "source": "/srv", "calendar": "weekly"},
        ]}
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "backup-jobs.json"
            marker = path.with_name("backup-initial-pending")
            marker.write_text("root\nretired\n")
            with (
                patch.object(policy, "POLICY", path),
                patch.object(policy.os, "geteuid", return_value=0),
                patch.object(policy, "read_policy", return_value=current),
                patch.object(policy, "protected_file"),
                patch.object(policy, "timers") as timers,
                patch.object(policy, "checked_call") as command,
            ):
                policy.main(["--initial"])
            timers.assert_called_once_with({"jobs": [root_job()]})
            command.assert_called_once_with("/usr/bin/systemctl", "start", "--no-block", "nexora-backup-job@root.service")
            self.assertFalse(marker.exists())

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
