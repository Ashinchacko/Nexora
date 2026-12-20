"""Run the actual request dispatcher, private ledger and worker in a disposable home."""

import hashlib
from concurrent.futures import ThreadPoolExecutor
import io
import json
import os
from pathlib import Path
import runpy
import stat
import subprocess
import unittest
from unittest import mock
from uuid import uuid4
import zipfile

from test_helper import HELPER, ScratchFixture


def digest(data):
    return hashlib.sha256(data).hexdigest()


class RecoveryFixture(ScratchFixture):
    def setUp(self):
        super().setUp()
        self.home = self.scratch / "fixture-home"
        self.home.mkdir()
        self.private = self.home / ".nexora-files"
        module = runpy.run_path(str(HELPER))
        self.worker = module["worker"]
        self.api = module["request"]
        self.env = self.api.__globals__
        self.dispatch = mock.Mock(return_value=subprocess.CompletedProcess([], 0, stdout=b""))
        sandbox = mock.Mock(wraps=subprocess)
        sandbox.run = self.dispatch
        sandbox.SubprocessError = subprocess.SubprocessError
        self.enterContext(mock.patch.dict(self.env, {
            "HOME": str(self.home), "available": lambda: True, "installed": lambda: True, "subprocess": sandbox,
        }))
        self.mid = self.inspect(self.base)["mountId"]

    def call(self, op, payload=b"", **fields):
        stdin = io.BytesIO(json.dumps(dict(op=op, **fields)).encode() + b"\n" + payload)
        with mock.patch.dict(self.env, {"sys": mock.Mock(stdin=mock.Mock(buffer=stdin))}):
            return self.api()

    def rejected(self, codes, op, payload=b"", **fields):
        with self.assertRaises((self.env["Failure"], OSError)) as denied:
            self.call(op, payload, **fields)
        self.assertIn(self.env["error"](denied.exception)["code"], codes)

    def arguments(self, path, **fields):
        return dict(jobId=str(uuid4()), path=str(path), identity=self.inspect(path)["identity"],
                    mountId=self.mid, **fields)

    def run_job(self, op, args, status="succeeded"):
        self.assertEqual(self.call(op, **args)["job"]["status"], "queued")
        self.worker(args["jobId"])
        result = self.call("job", jobId=args["jobId"])["job"]
        self.assertEqual(result["status"], status, result)
        self.assertEqual(self.call(op, **args)["job"], result)
        return result


class RecoveryTest(RecoveryFixture):
    def test_startup_timeout_after_claim_returns_the_original_result(self):
        original = self.make_file("one")
        args = self.arguments(original)

        def lost_ack(command, **_):
            self.worker(command[-1])
            raise subprocess.TimeoutExpired(command, 8)

        self.dispatch.side_effect = lost_ack
        result = self.call("delete", **args)["job"]
        self.assertEqual(result["status"], "succeeded")
        self.assertFalse(original.exists())
        self.assertEqual(self.call("delete", **args)["job"], result)
        self.dispatch.assert_called_once()

    def test_failed_startup_is_a_recorded_failure_and_never_retried(self):
        args = self.arguments(self.make_file("one"))
        self.dispatch.side_effect = OSError("startup failed")
        result = self.call("delete", **args)["job"]
        self.assertEqual(result["status"], "failed")
        self.assertEqual(self.call("delete", **args)["job"], result)
        self.assertEqual(self.call("job", jobId=args["jobId"])["job"], result)
        self.dispatch.assert_called_once()

    def test_job_limit_and_worker_boot_binding(self):
        args = [self.arguments(self.make_file(str(n))) for n in range(4)]
        for request in args[:3]:
            self.call("delete", **request)
        self.rejected(["busy"], "delete", **args[-1])
        with mock.patch.dict(self.env, {"boot_id": lambda: "another-boot"}):
            self.worker(args[0]["jobId"])
        self.assertEqual(self.call("job", jobId=args[0]["jobId"])["job"]["code"], "changed")
        self.assertTrue(Path(args[0]["path"]).exists())
        self.run_job("delete", args[-1])

    def test_link_metadata_and_unlink_never_touch_the_target(self):
        sentinel = self.make_file("sentinel")
        link = self.base / "link"
        for target in (sentinel, self.base / ".ssh", self.base / "missing"):
            link.symlink_to(target)
            details = self.inspect(link)
            self.assertTrue(details["symlink"] and details["canDelete"])
            self.assertFalse(any(details[key] for key in ("canRename", "readable", "writable", "canChmod")))
            self.assertIsNone(details["acl"])
            args = self.arguments(link)
            self.rejected(["protected"], "chmod", **args, mode="0777")
            self.rejected(["protected"], "download_info", path=str(link), mountId=self.mid)
            self.run_job("delete", args)
            self.assertFalse(link.is_symlink())
            self.assertEqual(sentinel.read_bytes(), b"fixture\n")

    def test_replaced_link_and_parent_links_fail_closed(self):
        link = self.base / "link"
        link.symlink_to(self.base)
        args = self.arguments(link)
        self.call("delete", **args)
        link.unlink()
        link.write_bytes(b"new")
        self.worker(args["jobId"])
        self.assertEqual(self.call("job", jobId=args["jobId"])["job"]["status"], "failed")
        self.assertEqual(link.read_bytes(), b"new")

    def test_nested_mount_alias_and_protected_tree_members(self):
        for name in (".snapshots", ".nexora-backup", ".nexora-backups", ".nexora-files"):
            protected = self.base / name
            protected.mkdir()
            self.rejected(["protected"], "inspect", path=str(protected))
            self.run_job("delete", self.arguments(self.base), status="failed")
            self.assertTrue(protected.is_dir())
            protected.rmdir()
        table = self.env["mount_table"]()
        table[self.mid]["_subtree"] = "/@/.snapshots/20/snapshot"
        with mock.patch.dict(self.env, {"mount_table": lambda: table}):
            self.rejected(["protected"], "inspect", path=str(self.base))

    def test_recursive_permissions_preflight_and_size(self):
        folder = self.base / "group"
        folder.mkdir()
        folder.chmod(0o1755)
        file = folder / "data"
        file.write_bytes(b"test")
        link = self.base / "link"
        link.symlink_to(file)
        args = self.arguments(self.base, mode="0750", fileMode="0640", recursive=True)
        self.run_job("chmod", args, status="failed")
        self.assertEqual(stat.S_IMODE(folder.stat().st_mode), 0o1755)
        link.unlink()
        args = self.arguments(self.base, mode="0750", fileMode="0640", recursive=True)
        self.assertEqual(self.run_job("chmod", args)["entries"], 3)
        self.assertEqual(stat.S_IMODE(folder.stat().st_mode), 0o1750)
        self.assertEqual(stat.S_IMODE(file.stat().st_mode), 0o640)
        self.run_job("chown", self.arguments(self.base, ownerGid=os.getegid(), recursive=True))
        result = self.run_job("size", self.arguments(self.base))
        self.assertEqual((result["bytes"], result["total"], result["entries"]), (4, 4, 3))

    def test_folder_size_cancellation_is_persistent_and_scoped(self):
        path = self.base / "measure"
        path.mkdir()
        (path / "file").write_bytes(b"data")
        size = self.arguments(path)
        self.call("size", **size)
        self.assertEqual(self.call("cancel_size", jobId=size["jobId"])["job"]["status"], "cancelled")
        self.worker(size["jobId"])
        self.assertEqual(self.call("size", **size)["job"]["status"], "cancelled")
        deletion = self.arguments(path)
        self.call("delete", **deletion)
        self.rejected(["invalid"], "cancel_size", jobId=deletion["jobId"])
        self.assertTrue(path.is_dir())

    def test_running_size_honors_cancellation_and_keeps_the_tree(self):
        path = self.base / "measure"
        path.mkdir()
        data = path / "file"
        data.write_bytes(b"data")
        size = self.arguments(path)
        self.call("size", **size)
        mutate = self.env["mutate"]

        def cancel_while_running(req, progress):
            self.assertEqual(self.call("cancel_size", jobId=size["jobId"])["job"]["status"], "running")
            return mutate(req, progress)

        with mock.patch.dict(self.env, {"mutate": cancel_while_running}):
            self.worker(size["jobId"])
        result = self.call("job", jobId=size["jobId"])["job"]
        self.assertEqual(result["status"], "cancelled")
        self.assertGreaterEqual(result["updated"], result["created"])
        self.assertEqual(data.read_bytes(), b"data")

    def test_lost_worker_keeps_an_interrupted_receipt_without_restarting(self):
        path = self.make_file("unprocessed")
        args = self.arguments(path)
        self.call("delete", **args)
        with self.env["history"]() as records:
            records[0].update(status="running", pid=2**30, token="previous-boot")
        job = self.call("job", jobId=args["jobId"])["job"]
        self.assertEqual(job["status"], "interrupted")
        self.assertGreaterEqual(job["updated"], job["created"])
        self.assertEqual(self.call("delete", **args)["job"], job)
        self.dispatch.assert_called_once()
        self.assertTrue(path.exists())

    def test_zip_contents_are_exact_private_and_releasable(self):
        entry = self.make_file("unicode ' に")
        (self.base / "empty").mkdir()
        args = self.arguments(self.base)
        receipt = self.run_job("zip", args)
        self.assertEqual(receipt["total"], len(entry.read_bytes()))
        key = dict(jobId=args["jobId"])
        result = self.call("archive", **key)
        path = self.private / (key["jobId"] + ".zip")
        self.assertEqual(Path(result["path"]), path)
        self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
        self.assertEqual(result["sha256"], digest(path.read_bytes()))
        with zipfile.ZipFile(path) as archive:
            self.assertEqual(archive.read("files/" + entry.name), entry.read_bytes())
            self.assertIn("files/empty/", archive.namelist())
        self.rejected(["protected"], "inspect", path=str(path))
        self.rejected(["invalid"], "archive", path=str(entry), **key)
        for _ in range(2):
            self.assertTrue(self.call("archive_release", **key)["released"])
        self.rejected(["missing"], "archive", **key)
        self.assertFalse(path.exists())

    def test_zip_extraction_publishes_only_complete_tree(self):
        source = self.base / "archive.zip"
        with zipfile.ZipFile(source, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("nested/folder/file", b"extracted")
            archive.writestr("empty/", b"")
            archive.writestr("empty-file", b"")
        target = self.base / "output"
        args = self.arguments(source, destination=str(target), destinationMountId=self.mid)
        self.assertEqual(self.call("extract", **args)["job"]["status"], "queued")
        self.assertFalse(target.exists())
        self.worker(args["jobId"])
        result = self.call("job", jobId=args["jobId"])["job"]
        self.assertEqual(result["status"], "succeeded")
        self.assertEqual(result["bytes"], 9)
        self.assertEqual((target / "nested/folder/file").read_bytes(), b"extracted")
        self.assertTrue((target / "empty").is_dir())
        self.assertEqual((target / "empty-file").stat().st_mode & 0o777, 0o600)
        self.assertEqual(self.call("extract", **args)["job"], result)

    def test_zip_extraction_rejects_unsafe_entries_and_existing_destinations(self):
        source = self.base / "archive.zip"
        target = self.base / "output"
        for member in ("../outside", "/outside", ".ssh/copy", "folder\\outside"):
            with zipfile.ZipFile(source, "w") as archive:
                archive.writestr("okay", b"staged")
                archive.writestr(member, b"unsafe")
            self.run_job("extract", self.arguments(source, destination=str(target), destinationMountId=self.mid),
                         status="failed")
            self.assertFalse(target.exists())
            self.assertEqual(set(self.base.iterdir()), {source})
        link = zipfile.ZipInfo("unsafe-link")
        link.create_system = 3
        link.external_attr = (stat.S_IFLNK | 0o777) << 16
        with zipfile.ZipFile(source, "w") as archive:
            archive.writestr(link, "other")
        self.run_job("extract", self.arguments(source, destination=str(target), destinationMountId=self.mid),
                     status="failed")
        self.assertFalse(target.exists())

        target.write_bytes(b"keep")
        args = self.arguments(source, destination=str(target), destinationMountId=self.mid)
        self.rejected(["conflict"], "extract", **args)
        self.rejected(["invalid"], "extract", **args, conflict="replace")
        self.assertEqual(target.read_bytes(), b"keep")

    def test_zip_cancel_while_queued_unsafe_name_and_substitution(self):
        args = self.arguments(self.base)
        self.call("zip", **args)
        self.call("archive_release", jobId=args["jobId"])
        self.worker(args["jobId"])
        self.assertEqual(self.call("job", jobId=args["jobId"])["job"]["code"], "cancelled")
        self.assertFalse(list(self.private.glob("*.zip")))
        unsafe = self.make_file("..\\bad")
        self.run_job("zip", self.arguments(self.base), status="failed")
        self.assertFalse(list(self.private.glob("*.zip")))
        unsafe.unlink()
        args = self.arguments(self.base)
        self.run_job("zip", args)
        path = self.private / (args["jobId"] + ".zip")
        path.write_bytes(b"replaced")
        self.rejected(["changed"], "archive_release", jobId=args["jobId"])
        self.rejected(["changed"], "archive", jobId=args["jobId"])
        self.assertTrue(path.exists())

    def test_older_receipt_and_skips_remain_authoritative(self):
        source = self.make_file("source")
        dest = self.make_file("existing")
        skipped = self.arguments(source, destination=str(dest), destinationMountId=self.mid, conflict="skip")
        receipt = self.call("copy", **skipped)["job"]
        self.assertEqual(receipt["status"], "skipped")
        self.assertFalse(self.dispatch.called)
        args = self.arguments(source)
        with mock.patch.dict(self.env, {"HISTORY": 2}):
            completed = self.run_job("delete", args)
            for _ in range(2):
                self.run_job("size", self.arguments(self.base))
            source.write_bytes(b"do not repeat deletion")
            self.assertEqual(self.call("job", jobId=args["jobId"])["job"], completed)
            self.assertEqual(self.call("delete", **args)["job"], completed)
            self.assertEqual(self.call("copy", **skipped)["job"], receipt)
            self.rejected(["conflict"], "delete", **dict(args, identity="stale"))
            self.assertTrue(source.exists())
            self.assertEqual(len(self.call("jobs")["jobs"]), 2)
        self.rejected(["missing"], "job", jobId=str(uuid4()))

    def test_remote_download_hash_and_identity_reject_changes(self):
        file = self.make_file("plain", b"plain")
        args = dict(path=str(file), mountId=self.mid, identity=self.inspect(file)["identity"])
        result = self.call("download_info", **args)
        self.assertEqual(result["sha256"], digest(file.read_bytes()))
        self.assertEqual(self.call("inspect", **args)["identity"], result["identity"])
        file.write_bytes(b"changed")
        self.rejected(["changed"], "download_info", **args)
        self.rejected(["changed"], "inspect", **args)


class UploadTest(RecoveryFixture):
    def setUp(self):
        super().setUp()
        self.key = dict(transferId=str(uuid4()))
        self.target = self.base / "upload"
        self.data = b"first" + b"second"
        self.args = dict(self.key, path=str(self.target), size=len(self.data), sha256=digest(self.data),
                         mountId=self.mid)

    def chunk(self, data, offset=0):
        return self.call("upload_chunk", data, **self.key, size=len(data), sha256=digest(data), offset=offset)

    def test_concurrent_full_size_chunks_and_finish_publish_once(self):
        data = bytes(range(256)) * (4 * 1024 * 1024 // 256)
        args = dict(self.args, sha256=digest(data), size=len(data))
        self.call("upload_begin", **args)
        chunk = dict(self.key, op="upload_chunk", size=len(data), offset=0, sha256=digest(data))

        def send(fields):
            return self.env["upload_request"](fields, io.BytesIO(data))

        with ThreadPoolExecutor(max_workers=2) as executor:
            replies = list(executor.map(send, [chunk] * 2))
            self.assertEqual([r["offset"] for r in replies], [len(data)] * 2)
            finished = list(executor.map(send, [dict(self.key, op="upload_finish")] * 2))
        self.assertEqual(finished[0], finished[1])
        self.assertEqual(finished[0]["status"], "succeeded")
        self.assertEqual(self.target.read_bytes(), data)
        self.assertEqual(list(self.base.iterdir()), [self.target])

    def test_cancel_after_unsafe_destination_appears_touches_only_staging(self):
        self.call("upload_begin", **self.args)
        self.chunk(self.data)
        sentinel = self.make_file("sentinel", b"untouched")
        self.target.symlink_to(sentinel)
        self.rejected(["protected"], "upload_finish", **self.key)
        result = self.call("upload_cancel", **self.key)
        self.assertEqual(result["status"], "cancelled")
        self.assertEqual(sentinel.read_bytes(), b"untouched")
        self.assertTrue(self.target.is_symlink())
        self.assertEqual(len(list(self.base.iterdir())), 2)

    def test_invalid_ids_and_fields_never_open_an_upload(self):
        self.rejected(["invalid"], "upload_begin", **dict(self.args, transferId="../../bad"))
        self.rejected(["invalid"], "upload_status", **self.key, path="/etc")
        self.rejected(["invalid"], "upload_cancel", **self.key, offset=0)
        self.rejected(["missing"], "upload_status", **self.key)
        self.assertFalse(self.private.exists())

    def test_folder_upload_binds_the_parent_before_creating_staging(self):
        parent = self.base / "subfolder"
        parent.mkdir()
        target = parent / "upload"
        info = parent.stat()
        key = f"{info.st_dev}:{info.st_ino}"
        args = dict(self.args, path=str(target), parentKey=key)
        parent.rename(self.base / "old-folder")
        parent.mkdir()
        self.rejected(["changed"], "upload_begin", **args)
        self.assertEqual(list(parent.iterdir()), [])
        replacement = parent.stat()
        args["parentKey"] = f"{replacement.st_dev}:{replacement.st_ino}"
        self.assertEqual(self.call("upload_begin", **args)["offset"], 0)
        self.assertEqual(self.call("upload_cancel", **self.key)["status"], "cancelled")
        self.assertEqual(list(parent.iterdir()), [])

    def test_resume_duplicate_chunk_full_verification_and_commit_replay(self):
        self.assertEqual(self.call("upload_begin", **self.args)["offset"], 0)
        for _ in range(2):
            self.assertEqual(self.chunk(b"first")["offset"], 5)
        resume = self.call("upload_begin", **self.args)
        self.assertEqual(resume["prefixSha256"], digest(b"first"))
        self.assertEqual(resume, self.call("upload_status", **self.key))
        self.assertFalse(self.target.exists())
        self.rejected(["changed"], "upload_finish", **self.key)
        self.assertEqual(self.chunk(b"second", 5)["offset"], len(self.data))
        committed = self.call("upload_finish", **self.key)
        self.assertEqual(committed["status"], "succeeded")
        self.assertEqual(self.target.read_bytes(), self.data)
        self.assertEqual(self.call("upload_begin", **self.args), committed)
        for op in ("upload_cancel", "upload_status", "upload_finish"):
            self.assertEqual(self.call(op, **self.key), committed)
        self.assertEqual(list(self.base.iterdir()), [self.target])

    def test_corrupt_overrun_gap_changed_request_and_cancel(self):
        self.call("upload_begin", **self.args)
        for data in (b"x", b"wrong", b"first+extra"):
            self.rejected(["checksum"], "upload_chunk", data, **self.key, sha256=digest(b"first"), size=5, offset=0)
        self.rejected(["offset"], "upload_chunk", b"f", **self.key, sha256=digest(b"f"), size=1, offset=1)
        self.rejected(["invalid"], "upload_chunk", b"", **self.key, sha256=digest(b""), size=2**28, offset=0)
        self.rejected(["conflict"], "upload_begin", **dict(self.args, size=0))
        self.assertEqual(self.call("upload_status", **self.key)["offset"], 0)
        self.chunk(b"x" * len(self.data))
        self.rejected(["checksum"], "upload_finish", **self.key)
        for _ in range(2):
            self.assertEqual(self.call("upload_cancel", **self.key)["status"], "cancelled")
        self.assertFalse(list(self.base.iterdir()))

    def test_changed_mount_parent_and_staged_inode(self):
        self.call("upload_begin", **self.args)
        with mock.patch.dict(self.env, {"boot_id": lambda: "different"}):
            self.rejected(["changed"], "upload_status", **self.key)
        previous = self.base.rename(self.scratch / "previous")
        self.base.mkdir()
        self.rejected(["changed"], "upload_status", **self.key)
        self.base.rmdir()
        previous.rename(self.base)
        staged = next(self.base.iterdir()) / "item"
        staged.rename(staged.with_suffix(".old"))
        staged.write_bytes(b"unrelated")
        self.rejected(["changed"], "upload_status", **self.key)
        self.rejected(["changed"], "upload_cancel", **self.key)
        self.assertEqual(staged.read_bytes(), b"unrelated")

    def test_unacknowledged_tail_ignored_and_lost_publish_ack_recovered(self):
        self.call("upload_begin", **self.args)
        self.chunk(b"first")
        stage = next(self.base.iterdir()) / "item"
        with stage.open("ab") as f:
            f.write(b"not durable")
        self.assertEqual(self.call("upload_status", **self.key)["prefixSha256"], digest(b"first"))
        self.chunk(b"second", 5)
        with mock.patch.dict(self.env, {"complete_upload": mock.Mock(side_effect=InterruptedError)}):
            with self.assertRaises(InterruptedError):
                self.call("upload_finish", **self.key)
        self.assertEqual(self.call("upload_status", **self.key)["status"], "succeeded")
        self.assertEqual(self.target.read_bytes(), self.data)
        self.assertEqual(list(self.base.iterdir()), [self.target])

    def test_competing_writer_never_overwritten_and_cancel_works(self):
        self.call("upload_begin", **self.args)
        self.chunk(self.data)
        self.target.write_bytes(b"competitor")
        self.rejected(["changed"], "upload_finish", **self.key)
        self.call("upload_cancel", **self.key)
        self.assertEqual(self.target.read_bytes(), b"competitor")

    def test_explicit_replace_requires_unchanged_identity_and_preserves_mode(self):
        self.target.write_bytes(b"old")
        self.target.chmod(0o640)
        args = dict(self.args, conflict="replace")
        self.rejected(["changed"], "upload_begin", **args)
        args["identity"] = self.inspect(self.target)["identity"]
        self.call("upload_begin", **args)
        self.chunk(self.data)
        self.target.write_bytes(b"changed")
        self.rejected(["changed"], "upload_finish", **self.key)
        self.call("upload_cancel", **self.key)
        self.assertEqual(self.target.read_bytes(), b"changed")
        self.key["transferId"] = str(uuid4())
        self.call("upload_begin", **dict(args, **self.key, identity=self.inspect(self.target)["identity"]))
        self.chunk(self.data)
        self.call("upload_finish", **self.key)
        self.assertEqual(self.target.read_bytes(), self.data)
        self.assertEqual(stat.S_IMODE(self.target.stat().st_mode), 0o640)

    def test_skip_keep_both_and_empty_upload(self):
        self.target.write_bytes(b"keep")
        self.assertEqual(self.call("upload_begin", **self.args, conflict="skip")["status"], "skipped")
        self.key["transferId"] = str(uuid4())
        empty = dict(self.args, **self.key, size=0, sha256=digest(b""), conflict="keepBoth")
        self.call("upload_begin", **empty)
        new = self.call("upload_finish", **self.key)
        self.assertEqual(Path(new["path"]).read_bytes(), b"")
        self.assertEqual(self.target.read_bytes(), b"keep")


if __name__ == "__main__":
    unittest.main()
