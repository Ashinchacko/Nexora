"""Exercise selected identities and persistent operation decisions without real disks."""

import base64
import contextlib
from dataclasses import replace
import io
import json
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "storage-provision"))
import engine
from common import StorageError
from inventory import Disk


def drive(index=1, **changes):
    path = f"/dev/sd{chr(96 + index)}"
    disk = Disk(path, "Fixture disk", f"Serial-{index}", 10**12, (), (), (),
                (path, f"8:{index}", str(index), f"serial-{index}", ()))
    return replace(disk, **changes)


def plan(*disks, **overrides):
    return {"id": "a" * 32, "name": "Test volume", "label": "Test_volume", "target": "/Storage/Test_volume",
            "profile": "single", "purpose": "general", "snapshot": "skip", "subvolume": "files",
            "calendar": None, "daily": None, "weekly": None, "monthly": None,
            "devices": [{"id": engine.drive_id(disk), "revision": engine.revision(disk)} for disk in disks],
            "confirmation": "Test volume", "erase": False, "reviewed_at": engine.stamp(), **overrides}


def encode(request):
    return base64.urlsafe_b64encode(json.dumps(request).encode()).decode().rstrip("=")


def compact_plan(*disks, **overrides):
    return {"id": "a" * 32, "name": "Media_Storage", "profile": "single", "erase": False,
            "reviewed_at": engine.stamp(), "confirm": "Media_Storage",
            "drives": [{"id": engine.drive_id(disk), "revision": engine.revision(disk)} for disk in disks],
            **overrides}


class ProvisionPlanTests(unittest.TestCase):
    def test_single_and_raid_drive_counts_validate(self):
        disks = tuple(drive(i) for i in range(1, 5))
        for profile, count in (("single", 1), ("raid0", 1), ("raid0", 2), ("raid1", 2), ("raid1", 3), ("raid10", 3), ("raid10", 4)):
            request = plan(*disks[:count], profile=profile)
            self.assertEqual(engine.parse_request(encode(request)), request)
        with self.assertRaisesRegex(StorageError, "required number"):
            engine.parse_request(encode(plan(*disks[:2], profile="raid10")))
        with self.assertRaisesRegex(StorageError, "required number"):
            engine.parse_request(encode(compact_plan(disks[0], profile="raid1")), compact_only=True)

    def test_rejects_destructive_request_changes_and_expired_review(self):
        for fields in ({"target": "/etc"}, {"target": "/Storage/../etc"}, {"label": "General_Storage"},
                       {"confirmation": "different"}, {"purpose": ["general"]}, {"reviewed_at": 1}):
            with self.subTest(fields=fields), self.assertRaises(StorageError):
                engine.parse_request(encode(plan(drive(), **fields)))
        with self.assertRaises(StorageError):
            engine.parse_request(encode(plan(drive(), drive(), profile="raid1")))

    def test_compact_names_derive_all_mount_configuration_for_each_profile(self):
        disks = tuple(drive(i) for i in range(1, 5))
        for profile, count in (("single", 1), ("raid0", 1), ("raid0", 2), ("raid1", 2), ("raid1", 3), ("raid10", 3), ("raid10", 4)):
            with self.subTest(profile=profile):
                request = compact_plan(*disks[:count], profile=profile)
                actual = engine.parse_request(encode(request), compact_only=True)
                self.assertEqual(actual, {"id": request["id"], "name": "Media_Storage", "profile": profile,
                                          "target": "/Storage/Media_Storage", "label": "Media_Storage",
                                          "subvolume": "volume-" + request["id"], "erase": False,
                                          "reviewed_at": request["reviewed_at"], "devices": request["drives"]})

    def test_compact_request_rejects_reserved_names_overrides_and_old_backups(self):
        for name in ("GENERAL_STORAGE", "MAIN", "../boot", "Media Storage", "Media.1"):
            with self.subTest(name=name), self.assertRaises(StorageError):
                engine.parse_request(encode(compact_plan(drive(), name=name, confirm=name)))
        for override in ({"confirm": "different"}, {"target": "/etc"}, {"reviewed_at": 1},
                         {"erase": "true"}, {"snapshot": "manual"}, {"profile": "raid10"}):
            with self.subTest(override=override), self.assertRaises(StorageError):
                engine.parse_request(encode(compact_plan(drive(), **override)), compact_only=True)
        with self.assertRaisesRegex(StorageError, "no longer supported"):
            engine.parse_request(encode(plan(drive(), snapshot="manual")))
        with self.assertRaisesRegex(StorageError, "Invalid provisioning fields"):
            engine.parse_request(encode(plan(drive())), compact_only=True)

    def test_released_storage_history_no_longer_reserves_a_name_after_verified_deletion(self):
        create = {"operation": "create", "status": "succeeded", "fsid": "previous", "plan": {"name": "Media"}}
        delete = {"operation": "delete", "status": "succeeded", "uuid": "previous"}
        scrub = {"operation": "scrub", "status": "succeeded"}
        self.assertEqual(list(engine.reserved_job_plans([create, scrub, delete])), [])
        self.assertEqual(list(engine.reserved_job_plans([create, scrub])), [(create["plan"], False)])

    def test_partial_decommission_protects_unchanged_member_identity(self):
        selected = drive()
        deletion = {"id": "b" * 32, "operation": "delete", "status": "partial", "change_started": True,
                    "review": {"members": [{"path": "/dev/sdz", "stable_id": selected.identity[3]}]}}
        with (patch.object(engine, "discover_disks", return_value=[selected]),
              patch.object(engine, "existing_jobs", return_value=[deletion]),
              patch.object(engine, "check_other_namespaces") as namespaces):
            current = engine.parse_request(encode(compact_plan(selected)))
            with self.assertRaisesRegex(StorageError, "unfinished RAID deletion"):
                engine.preflight(current)
        namespaces.assert_not_called()

    def test_background_submission_uses_enrolled_sudo_and_persists_before_launch(self):
        payload = encode(compact_plan(drive()))
        owner = SimpleNamespace(pw_name="owner", pw_uid=1000)
        journal = []
        with (patch.object(engine, "account", return_value=owner),
              patch.object(engine.sys.stdin, "isatty", return_value=False),
              patch.dict(engine.os.environ, {"SUDO_USER": "other", "SUDO_UID": "1001"}, clear=True),
              patch.object(engine, "acquire", return_value=contextlib.nullcontext()),
              patch.object(engine, "state_path", return_value=Mock(**{"exists.return_value": False})),
              patch.object(engine, "boot_id", return_value="current"),
              patch.object(engine, "preflight"), patch.object(engine, "atomic", side_effect=lambda *a, **k: journal.append(a[1])),
              patch.object(engine, "run", side_effect=lambda *a: self.assertEqual(journal[0]["status"], "queued")) as run,
              contextlib.redirect_stdout(io.StringIO()) as response):
            with self.assertRaisesRegex(StorageError, "enrolled account"):
                engine.submit(payload, background=True)
            run.assert_not_called()
            with patch.dict(engine.os.environ, {"SUDO_USER": "owner", "SUDO_UID": "1000"}, clear=True):
                engine.submit(payload, background=True)
        self.assertEqual(journal[0]["plan"]["account"], "owner")
        self.assertEqual(journal[0]["operation"], "create")
        self.assertEqual(json.loads(response.getvalue()), {"id": "a" * 32, "status": "queued"})
        run.assert_called_once_with("systemctl", "start", "--no-block", engine.unit("a" * 32))

    def test_background_delete_requires_exact_bound_name_before_queueing(self):
        request = {"id": "a" * 32, "delete": "12345678-1234-1234-1234-123456789abc", "review": "b" * 64,
                   "reviewed_at": engine.stamp(), "confirm": "media"}
        review = {"name": "Media", "review_id": request["review"], "profile": "raid1", "mount": "/Storage/Media"}
        with (patch("decommission_inventory.inspect_array", return_value=review),
              patch.object(engine, "state_path", return_value=Mock(**{"exists.return_value": False})),
              patch.object(engine, "acquire", return_value=contextlib.nullcontext()),
              patch.object(engine, "existing_jobs", return_value=[]),
              patch.object(engine, "boot_id", return_value="current"), patch.object(engine, "queue_job") as queue,
              contextlib.redirect_stdout(io.StringIO()) as response):
            with self.assertRaisesRegex(StorageError, "exact reviewed array name"):
                engine.submit_delete(request, "owner", background=True)
            queue.assert_not_called()
            engine.submit_delete({**request, "confirm": "Media"}, "owner", background=True)
        self.assertEqual(queue.call_args.args[0]["review"], review)
        self.assertEqual(json.loads(response.getvalue()), {"id": request["id"], "status": "queued"})

    def test_standalone_review_requires_remove_operation_and_rejects_dependencies(self):
        fsid = "12345678-1234-1234-1234-123456789abc"
        request = {"id": "a" * 32, "remove": fsid, "review": "b" * 64,
                   "reviewed_at": engine.stamp(), "confirm": "Media"}
        review = {"name": "Media", "review_id": request["review"], "profile": "single", "mount": "/Storage/Media"}
        with (patch("decommission_inventory.inspect_array", return_value=review) as inspect,
              patch.object(engine, "state_path", return_value=Mock(**{"exists.return_value": False})),
              patch.object(engine, "acquire", return_value=contextlib.nullcontext()),
              patch.object(engine, "existing_jobs", return_value=[]),
              patch.object(engine, "boot_id", return_value="current"), patch.object(engine, "queue_job") as queue,
              contextlib.redirect_stdout(io.StringIO())):
            delete = {key: value for key, value in request.items() if key != "remove"}
            with self.assertRaisesRegex(StorageError, "profile"):
                engine.submit_delete({**delete, "delete": fsid}, "owner", background=True)
            inspect.return_value = {**review, "blockers": ["A backup is still using the volume."]}
            with self.assertRaisesRegex(StorageError, "dependencies changed"):
                engine.submit_delete(request, "owner", background=True)
            queue.assert_not_called()
            inspect.return_value = review
            engine.submit_delete(request, "owner", background=True)
        self.assertEqual(queue.call_args.args[0]["operation"], "remove")
        self.assertEqual(queue.call_args.args[0]["review"], review)

    def test_protected_and_changed_devices_are_rejected(self):
        current = drive()
        for disk in (replace(current, mounts=("/boot",)), replace(current, reasons=("active swap",)),
                     replace(current, identity=(*current.identity[:2], "999", *current.identity[3:]))):
            with self.subTest(disk=disk), self.assertRaises(StorageError):
                engine.selected_disks(plan(current), [disk])
        protected = replace(current, reasons=("operating system",))
        with self.assertRaisesRegex(StorageError, "protected"):
            engine.selected_disks(plan(protected), [protected])

    def test_formatted_disk_requires_separate_acknowledgement(self):
        formatted = drive(signatures=("/dev/sda ext4",))
        with self.assertRaisesRegex(StorageError, "Acknowledge"):
            engine.selected_disks(plan(formatted), [formatted])
        self.assertEqual(engine.selected_disks(plan(formatted, erase=True), [formatted]), [formatted])

    def test_format_argument_profiles_and_force_are_scoped(self):
        fsid = "e7621278-819a-4ae3-81a7-82f71909012c"
        probe = f"TYPE=btrfs\nLABEL=Test_volume\nUUID={fsid}\nUUID_SUB={fsid}\n"
        for profile, metadata, signature in (("single", "dup", False), ("raid0", "raid0", False),
                                             ("raid1", "raid1", True), ("raid10", "raid10", True)):
            disk = drive(signatures=("/dev/sda ext4",) if signature else ())
            with patch.object(engine, "run", side_effect=["", "", "", probe]) as command:
                self.assertEqual(engine.format_filesystem(plan(disk, profile=profile, erase=True), [disk]),
                                 (fsid, ["/dev/sda"]))
            args = command.call_args_list[0].args
            self.assertEqual(args[:8], ("mkfs.btrfs", "-K", "-d", profile, "-m", metadata, "-L", "Test_volume"))
            self.assertEqual(args[8:], ("-f", "--", "/dev/sda") if signature else ("--", "/dev/sda"))

    def test_interrupted_and_consumed_jobs_do_not_format(self):
        job = {"id": "a" * 32, "status": "running", "boot": "old", "updated": 50}
        with (patch.object(engine, "read_job", return_value=job), patch.object(engine, "boot_id", return_value="new"),
              patch.object(engine, "acquire", return_value=contextlib.nullcontext()),
              patch.object(engine, "format_filesystem") as format_filesystem):
            self.assertEqual(engine.observed_status(job)["status"], "interrupted")
            with self.assertRaisesRegex(StorageError, "already used"):
                engine.work(job["id"])
        format_filesystem.assert_not_called()

    def test_validation_failure_is_recorded_without_attempting_format(self):
        job = {"id": "a" * 32, "status": "queued", "boot": "current", "stage": "validation",
               "created": engine.stamp(), "completed": [], "format_started": False,
               "plan": {"account": "owner"}}
        saved = Mock()
        with (patch.object(engine, "read_job", return_value=job), patch.object(engine, "boot_id", return_value="current"),
              patch.object(engine, "acquire", return_value=contextlib.nullcontext()),
              patch.object(engine, "account", return_value=SimpleNamespace(pw_name="owner")),
              patch.object(engine, "preflight", side_effect=StorageError("Drive changed.")),
              patch.object(engine, "atomic", saved), patch.object(engine, "format_filesystem") as format_filesystem):
            self.assertEqual(engine.work(job["id"]), 1)
        format_filesystem.assert_not_called()
        self.assertEqual(saved.call_args.args[1]["status"], "failed")
        self.assertEqual(saved.call_args.args[1]["error"], "Drive changed.")


if __name__ == "__main__":
    unittest.main()
