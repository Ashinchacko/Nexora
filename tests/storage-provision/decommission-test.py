"""Exercise RAID deletion validation and persistent operation without host devices."""

import contextlib
from copy import deepcopy
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "storage-provision"))
import engine
import decommission
from common import StorageError


ARRAY_UUID = "16c2119b-be68-4855-8b44-c8e982a515be"
BACKUP_UUID = "be4704a8-cd5d-4b85-9d26-1d67d405b445"
TARGET = "/Storage/Archive"
MEMBERS = ["/dev/test-raid01", "/dev/test-raid02"]


def review(**overrides):
    return {
        "uuid": ARRAY_UUID,
        "name": "Archive",
        "profile": "raid1",
        "mount": TARGET,
        "mounts": [TARGET],
        "mount_records": [{"target": TARGET, "id": "21"}],
        "members": [{"path": path} for path in MEMBERS],
        "review_id": "a" * 64,
        "blockers": [],
        **overrides,
    }


class FstabTests(unittest.TestCase):
    def test_removes_reviewed_rows_and_preserves_unrelated_content_byte_for_byte(self):
        unrelated_before = (
            "# Non-target rows use tabs and mixed spacing.\n"
            "  UUID=root\t/\tbtrfs\tsubvol=@\t0 0\n"
            f"UUID={BACKUP_UUID}   {TARGET}-backup   btrfs  defaults  0 0\n"
        )
        deleted = f"UUID={ARRAY_UUID}\t{TARGET}\tbtrfs\trw,subvol=main_pool\t0 0\n"
        unrelated_after = "# Final comment is preserved without a trailing newline"
        self.assertEqual(
            decommission.remove_fstab(unrelated_before + deleted + unrelated_after, review()),
            unrelated_before + unrelated_after,
        )

    def test_unrelated_or_ambiguous_references_require_manual_review(self):
        entry = f"UUID={ARRAY_UUID} {TARGET} btrfs defaults 0 0\n"
        for conflict in (
            f"UUID={BACKUP_UUID} {TARGET} ext4 defaults 0 0\n",
            f"LABEL=Archive {TARGET} btrfs defaults 0 0\n",
            f"UUID={ARRAY_UUID} /home btrfs defaults 0 0\n",
        ):
            with self.subTest(conflict=conflict), self.assertRaises(StorageError):
                decommission.remove_fstab(entry + conflict, review())


class WorkerAdmissionTests(unittest.TestCase):
    def test_expired_or_mismatched_inspection_cannot_queue_deletion(self):
        now = 1_000_000
        request = {"id": "c" * 32, "delete_storage": ARRAY_UUID, "review": "a" * 64,
                   "ticket": "d" * 32, "reviewed_at": now, "confirm": "Archive"}
        valid = {"account": "owner", "uuid": ARRAY_UUID, "review_id": "a" * 64,
                 "boot": "now", "at": now}
        for ticket in ({**valid, "account": "other"}, {**valid, "uuid": BACKUP_UUID},
                       {**valid, "at": now - engine.DELETION_REVIEW_TTL - 1}, {**valid, "boot": "old"}):
            with (self.subTest(ticket=ticket),
                  patch.object(engine, "require_host_mount_namespace"),
                  patch.object(engine, "acquire", return_value=contextlib.nullcontext()),
                  patch.object(engine, "state_path", return_value=Mock(**{"exists.return_value": False})),
                  patch.object(engine, "read_root_file", return_value=json.dumps(ticket)),
                  patch.object(engine, "boot_id", return_value="now"),
                  patch.object(engine, "stamp", return_value=now),
                  patch("decommission_inventory.inspect_array", return_value=review()),
                  patch.object(engine, "queue_job") as queue):
                with self.assertRaisesRegex(StorageError, "inspection expired or does not match"):
                    engine.submit_delete(request, "owner", background=True)
                queue.assert_not_called()

    def test_verified_standalone_submission_consumes_ticket_and_queues_exact_review(self):
        now = 1_000_000
        request = {"id": "c" * 32, "delete_storage": ARRAY_UUID, "review": "a" * 64,
                   "ticket": "d" * 32, "reviewed_at": now, "confirm": "Archive"}
        ticket = {"account": "owner", "uuid": ARRAY_UUID, "review_id": "a" * 64,
                  "boot": "now", "at": now}
        reviewed = review(profile="single", members=[{"path": "/dev/test-drive"}])
        with (patch.object(engine, "require_host_mount_namespace"),
              patch.object(engine, "acquire", return_value=contextlib.nullcontext()),
              patch.object(engine, "state_path", return_value=Mock(**{"exists.return_value": False})),
              patch.object(engine, "deletion_ticket_path") as ticket_path,
              patch.object(engine, "read_root_file", return_value=json.dumps(ticket)),
              patch.object(engine, "existing_jobs", return_value=[]),
              patch.object(engine, "boot_id", return_value="now"),
              patch.object(engine, "stamp", return_value=now),
              patch("decommission_inventory.inspect_array", return_value=reviewed),
              patch.object(engine, "announce_job"),
              patch.object(engine, "queue_job") as queue):
            engine.submit_delete(request, "owner", background=True)
            record = queue.call_args.args[0]
            self.assertEqual((record["id"], record["review"]), (request["id"], reviewed))
            self.assertTrue(record["verified_delete"])
            self.assertEqual(record["operation"], "delete")
            ticket_path.return_value.unlink.assert_called_once_with()

    def test_used_and_rebooted_requests_cannot_enter_decommission(self):
        for state, boot in (("running", "now"), ("succeeded", "now"), ("queued", "old")):
            job = {
                "id": "c" * 32, "status": state, "boot": boot, "created": engine.stamp(),
                "operation": "delete", "review": review(),
            }
            with (self.subTest(state=state, boot=boot),
                  patch.object(engine, "read_job", return_value=job),
                  patch.object(engine, "boot_id", return_value="now"),
                  patch.object(engine, "acquire", return_value=contextlib.nullcontext()),
                  patch.object(decommission, "run_job") as run_job):
                with self.assertRaisesRegex(StorageError, "expired or already used"):
                    engine.work(job["id"])
                run_job.assert_not_called()


def job_for(reviewed):
    return {"id": "c" * 32, "uuid": reviewed["uuid"], "review": reviewed, "released": []}


@contextlib.contextmanager
def mock_workflow(reviewed):
    with contextlib.ExitStack() as stack:
        stack.enter_context(patch.object(engine, "safe_directory"))
        mocked = {}
        for name in (
            "inspect_array", "prepare_fstab", "retire_schedules", "refuse_changed_mounts", "current_mount_id",
            "verify_unmounted_members", "replace_config", "retire_snapper", "remove_member_signature",
            "final_verification", "run",
        ):
            mocked[name] = stack.enter_context(patch.object(decommission, name))
        mocked["inspect_array"].return_value = deepcopy(reviewed)
        mocked["prepare_fstab"].return_value = (b"before", b"after")
        ids = {mount["target"]: str(mount["id"]) for mount in reviewed["mount_records"]}
        mocked["current_mount_id"].side_effect = ids.__getitem__
        stack.enter_context(patch.object(decommission, "BACKUP_STATE", Mock(**{"is_dir.return_value": False})))
        stack.enter_context(patch.object(decommission, "BACKUP_POLICY", Mock(**{"exists.return_value": False})))
        yield mocked


class WorkerExecutionTests(unittest.TestCase):
    def test_retires_nested_mounts_first_and_checkpoints_each_member(self):
        nested = f"{TARGET}/child"
        reviewed = review(profile="raid10", mounts=[TARGET, nested],
                          mount_records=[{"target": TARGET, "id": "21"}, {"target": nested, "id": "22"}],
                          members=[{"path": f"/dev/test-raid0{i}"} for i in range(1, 5)])
        job = job_for(reviewed)
        stages = []
        checkpoints = []
        with mock_workflow(reviewed) as mocked:
            decommission.run_job(job, stages.append, lambda: checkpoints.append(deepcopy(job)))
        self.assertEqual([entry.args for entry in mocked["run"].call_args_list[:2]],
                         [("umount", "--", nested), ("umount", "--", TARGET)])
        self.assertEqual(stages, ["fstab_backup", "schedules", "unmount", "fstab", "snapper",
                                  "signatures", "refresh", "verification", "complete"])
        paths = [member["path"] for member in reviewed["members"]]
        self.assertEqual(job["released"], paths)
        self.assertEqual([entry.get("erasing_member") for entry in checkpoints if "erasing_member" in entry], paths)
        self.assertEqual([entry.args[0]["path"] for entry in mocked["remove_member_signature"].call_args_list], paths)
        mocked["final_verification"].assert_called_once_with(reviewed)

    def test_verified_standalone_deletion_erases_only_reviewed_member(self):
        reviewed = review(profile="single", members=[{"path": "/dev/test-drive"}])
        job = {**job_for(reviewed), "operation": "delete", "verified_delete": True}
        with mock_workflow(reviewed) as mocked:
            decommission.run_job(job, Mock(), Mock())
            mocked["remove_member_signature"].assert_called_once_with(reviewed["members"][0], ARRAY_UUID)
            mocked["final_verification"].assert_called_once_with(reviewed)

    def test_standalone_removal_retires_the_mount_and_preserves_disk_and_policy(self):
        reviewed = review(profile="single", members=[{"path": "/dev/test-drive"}])
        job = {**job_for(reviewed), "operation": "remove"}
        stages = []
        with mock_workflow(reviewed) as mocked:
            decommission.run_job(job, stages.append, Mock())
        self.assertEqual([entry.args for entry in mocked["run"].call_args_list],
                         [("umount", "--", TARGET), ("systemctl", "daemon-reload")])
        mocked["replace_config"].assert_called_once_with(decommission.FSTAB, b"before", b"after", kind="fstab")
        mocked["retire_schedules"].assert_not_called()
        mocked["retire_snapper"].assert_not_called()
        mocked["remove_member_signature"].assert_not_called()
        mocked["final_verification"].assert_called_once_with(reviewed, preserve_signatures=True)
        self.assertEqual(stages, ["fstab_backup", "unmount", "fstab", "verification", "complete"])
        self.assertEqual(job["released"], ["/dev/test-drive"])
        self.assertTrue(job["change_started"])
        self.assertFalse(job.get("erase_started", False))

    def test_busy_standalone_unmount_can_be_reviewed_again_when_identity_is_unchanged(self):
        reviewed = review(profile="single", members=[{"path": "/dev/test-drive"}])
        job = {**job_for(reviewed), "operation": "remove"}
        with mock_workflow(reviewed) as mocked:
            mocked["run"].side_effect = StorageError("target is busy")
            with self.assertRaisesRegex(StorageError, "target is busy"):
                decommission.run_job(job, Mock(), Mock())
        self.assertFalse(job["change_started"])
        mocked["replace_config"].assert_not_called()
        mocked["remove_member_signature"].assert_not_called()

    def test_standalone_review_cannot_run_as_signature_erasing_raid_deletion(self):
        reviewed = review(profile="single", members=[{"path": "/dev/test-drive"}])
        with mock_workflow(reviewed) as mocked, self.assertRaisesRegex(StorageError, "profile"):
            decommission.run_job(job_for(reviewed), Mock(), Mock())
        mocked["run"].assert_not_called()
        mocked["remove_member_signature"].assert_not_called()

    def test_busy_unmount_prevents_config_changes_and_signature_removal(self):
        reviewed = review()
        job = job_for(reviewed)
        with mock_workflow(reviewed) as mocked:
            mocked["run"].side_effect = StorageError("target is busy")
            with self.assertRaisesRegex(StorageError, "target is busy"):
                decommission.run_job(job, Mock(), Mock())
        mocked["run"].assert_called_once_with("umount", "--", TARGET)
        mocked["replace_config"].assert_not_called()
        mocked["remove_member_signature"].assert_not_called()
        self.assertFalse(job.get("erase_started", False))

    def test_new_dependency_after_review_stops_before_unmount(self):
        reviewed = review()
        job = job_for(reviewed)
        with mock_workflow(reviewed) as mocked:
            mocked["inspect_array"].side_effect = [reviewed, review(blockers=["new local process"])]
            with self.assertRaisesRegex(StorageError, "dependencies changed"):
                decommission.run_job(job, Mock(), Mock())
        mocked["run"].assert_not_called()
        mocked["remove_member_signature"].assert_not_called()

    def test_changes_to_reviewed_snapshots_stop_after_retiring_schedules(self):
        reviewed = review(snapshots={"5": "first"})
        job = job_for(reviewed)
        with mock_workflow(reviewed) as mocked:
            mocked["inspect_array"].side_effect = [reviewed, review(snapshots={"5": "first", "6": "new"})]
            with self.assertRaisesRegex(StorageError, "dependencies changed"):
                decommission.run_job(job, Mock(), Mock())
        mocked["run"].assert_not_called()
        mocked["remove_member_signature"].assert_not_called()

    def test_partial_signature_failure_keeps_released_members_and_refuses_replay(self):
        reviewed = review()
        job = job_for(reviewed)
        checkpoints = []
        with mock_workflow(reviewed) as mocked:
            mocked["remove_member_signature"].side_effect = [None, StorageError("second member failed")]
            with self.assertRaisesRegex(StorageError, "second member failed"):
                decommission.run_job(job, Mock(), lambda: checkpoints.append(deepcopy(job)))
        self.assertEqual(job["released"], [MEMBERS[0]])
        self.assertEqual(checkpoints[-1]["released"], [MEMBERS[0]])
        self.assertEqual(checkpoints[-1]["erasing_member"], MEMBERS[1])
        self.assertTrue(checkpoints[-1]["erase_started"])
        mocked["final_verification"].assert_not_called()
        with mock_workflow(reviewed) as retry:
            with self.assertRaisesRegex(StorageError, "never resume"):
                decommission.run_job(job, Mock(), Mock())
        retry["remove_member_signature"].assert_not_called()

    def test_snapper_retirement_preserves_independent_backup_policy(self):
        local = {"id": "archive-local", "kind": "snapshot", "source": TARGET, "destination": TARGET,
                 "source_identity": {"uuid": ARRAY_UUID}, "destination_identity": {"uuid": ARRAY_UUID}}
        independent = {"id": "independent", "kind": "btrfs", "source": "/Storage/Other",
                       "destination": "/Storage/Backup", "destination_identity": {"uuid": BACKUP_UUID}}
        policy = json.dumps({"version": 1, "jobs": [local, independent]}).encode()
        with (patch.object(decommission, "read_config", return_value=(policy, None)),
              patch.object(decommission, "persist_copy"),
              patch.object(decommission, "replace_config") as replace_config):
            decommission.retire_snapper(review(backup_jobs=[local]), Path("/unused-fixture-output"))
        _, previous, revised = replace_config.call_args.args
        self.assertEqual(previous, policy)
        self.assertEqual(json.loads(revised), {"version": 1, "jobs": [independent]})


if __name__ == "__main__":
    unittest.main()
