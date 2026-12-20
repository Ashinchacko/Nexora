"""Exercise the native Files helper under the runner's unprivileged Linux account."""

import ctypes
from concurrent.futures import ThreadPoolExecutor
import errno
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
from uuid import uuid4


HELPER = Path(__file__).resolve().parents[2] / "deploy" / "files-sftp" / "nexora-files"
PRIVATE_MOUNTS = "NEXORA_FILES_TEST_PRIVATE_MOUNTS"
MS_RDONLY = 1
MS_BIND = 4096


class ScratchFixture(unittest.TestCase):
    def setUp(self):
        if os.geteuid() == 0:
            self.skipTest("Run as an ordinary Linux account")
        self.scratch = Path(self.enterContext(tempfile.TemporaryDirectory(prefix="nexora-files-")))
        self.base = self.scratch / "files"
        self.base.mkdir()
        self.command = [str(HELPER), "request"]
        if os.environ.get(PRIVATE_MOUNTS):
            self.command[:0] = [
                "setpriv", "--no-new-privs", "--inh-caps=-all", "--ambient-caps=-all",
                "--bounding-set=-all",
            ]

    def request(self, op, path=None, payload=b"", **fields):
        if path is not None:
            fields["path"] = str(path)
        header = json.dumps({"op": op, **fields}).encode()
        result = subprocess.run(
            self.command, input=header + b"\n" + payload, capture_output=True, timeout=12,
        )
        self.assertEqual(result.returncode, 0, (header, result.stderr.decode(errors="replace")))
        self.assertFalse(result.stderr, (header, result.stderr))
        return json.loads(result.stdout)

    def success(self, response):
        self.assertIs(response.get("ok"), True, response)
        return response

    def error(self, response, *codes):
        self.assertIs(response.get("ok"), False, response)
        self.assertIn(response.get("code"), codes, response)
        self.assertTrue(response.get("message"), response)

    def inspect(self, path):
        return self.success(self.request("inspect", path))

    def mutate(self, op, path, destination=None, **fields):
        source = path if path.exists() else path.parent
        source_info = self.inspect(source)
        fields.setdefault("mountId", source_info["mountId"])
        if source == path:
            fields.setdefault("identity", source_info["identity"])
        if destination is not None:
            fields["destination"] = str(destination)
            fields.setdefault("destinationMountId", self.inspect(destination.parent)["mountId"])
        return self.request(op, path, **fields)

    def make_file(self, name, content=b"fixture\n"):
        path = self.base / name
        path.write_bytes(content)
        return path


class HelperTest(ScratchFixture):
    def test_mount_catalog_and_root_action_guards(self):
        catalog = self.success(self.request("mounts"))
        self.assertEqual(catalog["uid"], os.geteuid())
        root = self.inspect(Path("/"))
        self.assertEqual(root["mount"], "/")
        self.assertIn(root["mountId"], {mount["mountId"] for mount in catalog["mounts"]})
        for action in ("canCreate", "canRename", "canDelete", "canChmod", "canChown"):
            self.assertIs(root[action], False, action)

    def test_empty_missing_and_permission_denial_are_distinct(self):
        self.assertEqual(list(self.base.iterdir()), [])
        info = self.inspect(self.base)
        self.assertTrue(info["readable"])
        self.assertTrue(info["canCreate"])
        self.error(self.request("inspect", self.base / "missing"), "missing")
        self.base.chmod(0o500)
        self.addCleanup(self.base.chmod, 0o700)
        info = self.inspect(self.base)
        self.assertFalse(info["canCreate"])
        self.error(self.mutate("mkdir", self.base / "denied"), "denied")
        self.assertEqual(list(self.base.iterdir()), [])
        self.base.chmod(0o400)
        self.error(self.request("inspect", self.base / "inaccessible"), "denied")

    def test_sticky_directory_allows_owner_to_delete(self):
        self.base.chmod(0o1700)
        member = self.base / "owned"
        self.success(self.mutate("create", member))
        self.assertEqual(member.stat().st_uid, os.geteuid())
        self.assertTrue(self.inspect(member)["canDelete"])
        self.success(self.mutate("delete", member))
        self.assertFalse(member.exists())

    def test_effective_acl_honors_owner_entry_over_named_user_entry(self):
        if not shutil.which("setfacl") or not shutil.which("getfacl"):
            self.skipTest("setfacl and getfacl are required for the POSIX ACL fixture")
        set_acl = subprocess.run(
            ["setfacl", "-m", f"u::r-x,u:{os.geteuid()}:rwx,m::rwx", str(self.base)],
            capture_output=True,
        )
        if b"Operation not supported" in set_acl.stderr:
            self.skipTest("Scratch filesystem does not support POSIX ACLs")
        self.assertEqual(set_acl.returncode, 0, set_acl.stderr)
        self.addCleanup(self.base.chmod, 0o700)
        info = self.inspect(self.base)
        self.assertIn("user::r-x", info["acl"])
        self.assertFalse(info["canCreate"])
        member = self.base / "denied"
        self.error(self.mutate("create", member), "denied")
        self.assertFalse(member.exists())

    def test_mkdir_create_and_rename_never_overwrite(self):
        folder = self.base / "a ' quoted À folder"
        self.success(self.mutate("mkdir", folder))
        self.error(self.mutate("mkdir", folder), "conflict")
        source = folder / "old"
        target = folder / "new ' æ"
        self.success(self.mutate("create", source))
        source.write_bytes(b"original")
        self.error(self.mutate("create", source), "conflict")
        target.write_bytes(b"competing")
        self.error(self.mutate("rename", source, target), "conflict")
        self.assertEqual(source.read_bytes(), b"original")
        self.assertEqual(target.read_bytes(), b"competing")
        target.unlink()
        self.success(self.mutate("rename", source, target))
        self.assertFalse(source.exists())
        self.assertEqual(target.read_bytes(), b"original")

    def test_permission_changes_require_current_identity(self):
        target = self.make_file("mode")
        current = self.inspect(target)
        self.assertTrue(current["canChmod"])
        self.success(self.mutate("chmod", target, mode="0640"))
        self.assertEqual(stat.S_IMODE(target.stat().st_mode), 0o640)
        self.error(self.mutate("chmod", target, mode="0777", identity=current["identity"]), "changed")
        self.assertEqual(stat.S_IMODE(target.stat().st_mode), 0o640)
        self.error(self.mutate("chmod", target, mode="4640"), "denied")
        self.assertEqual(stat.S_IMODE(target.stat().st_mode), 0o640)

    def test_group_change_keeps_owner_and_requires_account_membership(self):
        target = self.make_file("ownership")
        self.success(self.mutate("chown", target, ownerGid=os.getegid()))
        self.assertEqual(target.stat().st_uid, os.geteuid())
        self.assertEqual(target.stat().st_gid, os.getegid())
        unavailable = max({*os.getgroups(), os.getegid(), os.geteuid()}) + 1
        self.error(self.mutate("chown", target, ownerGid=unavailable), "denied")
        self.error(self.mutate("chown", target, ownerUid=unavailable), "denied")
        self.assertEqual(target.stat().st_uid, os.geteuid())
        self.assertEqual(target.stat().st_gid, os.getegid())

    def test_symlink_and_special_entries_remain_outside_mutations(self):
        outside = self.scratch / "outside"
        outside.mkdir()
        sentinel = outside / "untouched"
        sentinel.write_bytes(b"keep me")
        link = self.base / "link"
        link.symlink_to(outside, target_is_directory=True)
        mount_id = self.inspect(self.base)["mountId"]
        self.error(self.request("create", link / "new", mountId=mount_id), "protected", "unsupported", "denied")
        self.assertFalse((outside / "new").exists())
        self.error(self.request("delete", link, mountId=mount_id), "protected", "unsupported", "denied")
        self.assertTrue(link.is_symlink())
        fifo = self.base / "named-pipe"
        os.mkfifo(fifo)
        self.error(self.request("delete", fifo, mountId=mount_id), "protected", "unsupported", "denied")
        self.assertTrue(stat.S_ISFIFO(fifo.lstat().st_mode))
        protected = self.base / ".ssh"
        protected.mkdir()
        self.error(self.request("inspect", protected), "protected")
        self.error(self.request("create", protected / "denied", mountId=mount_id), "protected")
        self.assertEqual(list(protected.iterdir()), [])
        hard_link = self.base / "hard-link"
        os.link(sentinel, hard_link)
        self.assertTrue(self.inspect(hard_link)["protected"])
        self.error(self.request("delete", hard_link, mountId=mount_id), "protected")
        self.assertTrue(hard_link.samefile(sentinel))
        self.assertEqual(sentinel.read_bytes(), b"keep me")

    def test_stale_mount_or_item_identity_preserves_file(self):
        target = self.make_file("original")
        info = self.inspect(target)
        self.error(self.request("delete", target, identity=info["identity"]), "invalid")
        self.error(self.mutate("delete", target, mountId=info["mountId"] + 1), "changed", "protected")
        original = target.with_suffix(".previous")
        target.rename(original)
        target.write_bytes(b"replacement")
        self.error(self.mutate("delete", target, identity=info["identity"]), "changed")
        self.assertEqual(original.read_bytes(), b"fixture\n")
        self.assertEqual(target.read_bytes(), b"replacement")

    def test_missing_configured_mount_protects_its_backing_directory(self):
        backing = self.base / "configured-mount"
        backing.mkdir()
        functions = runpy.run_path(str(HELPER))
        inspect = functions["inspect"]
        mutate = functions["mutate"]
        with mock.patch.dict(inspect.__globals__, {"configured_mounts": lambda: [str(backing)]}):
            info = inspect(str(backing))
            self.assertTrue(info["protected"])
            self.assertFalse(info["canCreate"])
            new = backing / "wrong-filesystem"
            with self.assertRaises(functions["Failure"]) as denied:
                mutate({"op": "create", "path": str(new), "mountId": info["mountId"]})
            self.assertEqual(denied.exception.code, "changed")
            self.assertFalse(new.exists())

            parent = inspect(str(self.base))
            with self.assertRaises(functions["Failure"]) as denied:
                mutate({"op": "delete", "path": str(self.base), "mountId": parent["mountId"]})
            self.assertEqual(denied.exception.code, "protected")
            self.assertTrue(backing.is_dir())

    def test_copy_conflicts_skip_keep_both_and_replace(self):
        source = self.make_file("source.bin", b"source bytes")
        target = self.make_file("target.bin", b"preexisting")
        self.error(self.mutate("copy", source, target, conflict="fail"), "conflict")
        skipped = self.success(self.mutate("copy", source, target, conflict="skip"))
        self.assertIs(skipped["skipped"], True)
        self.assertEqual(target.read_bytes(), b"preexisting")
        kept = self.success(self.mutate("copy", source, target, conflict="keepBoth"))
        alternate = Path(kept["path"])
        self.assertEqual(alternate.parent, self.base)
        self.assertNotIn(alternate, (source, target))
        self.assertEqual(alternate.read_bytes(), b"source bytes")
        self.assertEqual(target.read_bytes(), b"preexisting")
        self.success(self.mutate("copy", source, target, conflict="replace"))
        self.assertEqual(target.read_bytes(), b"source bytes")
        self.assertEqual(source.read_bytes(), b"source bytes")

    def test_duplicate_numbers_the_new_file_in_the_same_directory(self):
        source = self.make_file(" original\\name.txt ")
        source.chmod(0o750)
        timestamp = 1_700_000_000_000_000_000
        os.utime(source, ns=(timestamp, timestamp))
        duplicate = self.success(self.mutate("copy", source, source, conflict="keepBoth"))
        target = Path(duplicate["path"])
        self.assertEqual(target.parent, self.base)
        self.assertNotEqual(source, target)
        self.assertEqual(target.suffix, source.suffix)
        self.assertIn("original\\name", target.name)
        self.assertEqual(stat.S_IMODE(target.stat().st_mode), 0o750)
        self.assertEqual(target.stat().st_mtime_ns, source.stat().st_mtime_ns)
        self.assertEqual(target.read_bytes(), source.read_bytes())

    def test_tree_copy_move_and_delete_preserve_source_until_success(self):
        tree = self.base / "tree"
        tree.mkdir()
        leaf = tree / "subtree" / "leaf"
        leaf.parent.mkdir()
        leaf.write_bytes(b"nested\x00content")
        self.error(self.mutate("copy", tree, tree / "nested-copy"), "invalid", "protected")
        self.assertEqual(list(tree.iterdir()), [leaf.parent])
        copied = self.base / "copied"
        moved = self.base / "moved"
        self.success(self.mutate("copy", tree, copied))
        moved.mkdir()
        self.error(self.mutate("move", copied, moved), "conflict")
        self.assertTrue(copied.is_dir())
        moved.rmdir()
        self.success(self.mutate("move", copied, moved))
        self.assertFalse(copied.exists())
        self.assertEqual((moved / leaf.relative_to(tree)).read_bytes(), leaf.read_bytes())
        self.success(self.mutate("delete", moved))
        self.assertFalse(moved.exists())
        self.assertEqual(leaf.read_bytes(), b"nested\x00content")

    def test_upload_retry_never_publishes_a_partial_or_overwrites(self):
        path = self.base / "upload"
        data = b"\x00first upload\x00"
        mount_id = self.inspect(self.base)["mountId"]
        self.error(self.request("write", path, data[:-1], mountId=mount_id, size=len(data)), "invalid", "io", "changed")
        self.assertEqual(list(self.base.iterdir()), [])
        self.success(self.request("write", path, data, mountId=mount_id, size=len(data)))
        self.assertEqual(path.read_bytes(), data)
        self.error(self.request("write", path, b"replace", mountId=mount_id, size=7), "conflict")
        self.assertEqual(list(self.base.iterdir()), [path])
        self.assertEqual(path.read_bytes(), data)

    def test_checksum_edit_rejects_stale_text_and_allows_refreshed_retry(self):
        path = self.make_file("draft.txt", b"original\n")
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        mount_id = self.inspect(path)["mountId"]
        external = b"external change\n"
        path.write_bytes(external)
        update = b"updated text\n"
        fields = {"mountId": mount_id, "size": len(update)}
        self.error(self.request("write", path, update, sha256=digest, **fields), "changed", "conflict")
        self.assertEqual(path.read_bytes(), external)
        digest = hashlib.sha256(external).hexdigest()
        self.success(self.request("write", path, update, sha256=digest, **fields))
        self.assertEqual(list(self.base.iterdir()), [path])
        self.assertEqual(path.read_bytes(), update)

    def test_simultaneous_uploads_publish_exactly_one_complete_file(self):
        path = self.base / "competing"
        mount_id = self.inspect(self.base)["mountId"]
        contents = [b"first" * 1024, b"second" * 1024]

        def upload(data):
            return self.request("write", path, data, mountId=mount_id, size=len(data))

        with ThreadPoolExecutor(max_workers=2) as executor:
            responses = list(executor.map(upload, contents))

        self.assertEqual(sum(response.get("ok") is True for response in responses), 1, responses)
        for response, data in zip(responses, contents):
            if response.get("ok") is True:
                self.assertEqual(path.read_bytes(), data)
            else:
                self.error(response, "conflict")
        self.assertEqual(list(self.base.iterdir()), [path])


class MountTest(ScratchFixture):
    def test_nested_same_device_bind_and_read_only_mount(self):
        if not os.environ.get(PRIVATE_MOUNTS):
            self.run_private_mount_fixture()
            return

        source = self.scratch / "mounted-source"
        source.mkdir()
        sentinel = source / "sentinel"
        sentinel.write_bytes(b"contents across an actual bind mount")
        anchor = self.base / "parent"
        anchor.mkdir()
        target = anchor / "bound"
        target.mkdir()

        libc = ctypes.CDLL(None, use_errno=True)
        if libc.mount(os.fsencode(source), os.fsencode(target), None, MS_BIND, None) != 0:
            failure = ctypes.get_errno()
            if failure in (errno.EPERM, errno.ENOSYS):
                self.skipTest(f"Private namespace bind is unavailable ({os.strerror(failure)})")
            self.fail(f"Private namespace bind failed ({os.strerror(failure)})")
        self.addCleanup(libc.umount2, os.fsencode(target), 0)

        parent = self.inspect(anchor)
        mounted = self.inspect(target)
        self.assertEqual(anchor.stat().st_dev, target.stat().st_dev)
        self.assertNotEqual(parent["mountId"], mounted["mountId"])
        self.assertFalse(mounted["readOnly"], mounted)
        create = target / "new"
        self.error(self.request("create", create, mountId=parent["mountId"]), "changed", "protected")
        self.error(self.mutate("delete", anchor), "protected", "changed", "unsupported")
        self.error(self.mutate("copy", anchor, self.base / "copy"), "protected", "changed", "unsupported")
        self.assertFalse(create.exists())
        self.assertEqual(sentinel.read_bytes(), b"contents across an actual bind mount")

        data = b"copy and move\x00across distinct mount IDs"
        original = self.make_file("original", data)
        copied = target / "copied"
        moved = target / "moved"
        self.error(self.mutate("copy", original, copied, destinationMountId=parent["mountId"]), "changed")
        self.assertFalse(copied.exists())
        self.success(self.mutate("copy", original, copied))
        self.assertEqual(original.read_bytes(), data)
        self.assertEqual((source / copied.name).read_bytes(), data)
        self.success(self.mutate("move", original, moved))
        self.assertFalse(original.exists())
        self.assertEqual((source / moved.name).read_bytes(), data)

        readonly = self.base / "readonly"
        readonly.mkdir()
        if libc.mount(b"tmpfs", os.fsencode(readonly), b"tmpfs", MS_RDONLY, b"size=1m,mode=0700") != 0:
            self.fail(f"Private read-only tmpfs mount failed ({os.strerror(ctypes.get_errno())})")
        self.addCleanup(libc.umount2, os.fsencode(readonly), 0)
        mounted = self.inspect(readonly)
        create = readonly / "new"
        self.assertTrue(mounted["readOnly"], mounted)
        self.assertFalse(mounted["canCreate"], mounted)
        self.error(self.request("create", create, mountId=mounted["mountId"]), "readonly")
        self.assertFalse(create.exists())

    def run_private_mount_fixture(self):
        if not shutil.which("unshare") or not shutil.which("setpriv"):
            self.skipTest("unshare and setpriv are required for an isolated mount fixture")
        namespace = ["unshare", "--map-current-user", "--keep-caps", "--mount"]
        check = subprocess.run(namespace + ["true"], capture_output=True, text=True, timeout=5)
        if check.returncode:
            self.skipTest(f"Private user/mount namespace unavailable ({check.stderr.strip()})")
        case = self.id().split(".", 1)[1]
        result = subprocess.run(
            namespace + [sys.executable, "-B", __file__, "-v", case],
            capture_output=True, text=True, timeout=35,
            env={**os.environ, PRIVATE_MOUNTS: "1"},
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        if "skipped=1" in result.stderr:
            self.skipTest(result.stderr.splitlines()[0])


class JobTest(ScratchFixture):
    def setUp(self):
        super().setUp()
        fixture_home = self.scratch / "fixture-home"
        fixture_home.mkdir()
        functions = runpy.run_path(str(HELPER))
        self.worker = functions["worker"]
        self.submit = functions["submit"]
        self.jobs = functions["jobs"]
        self.history = functions["history"]
        self.dispatch = mock.Mock()
        sandboxed_subprocess = mock.Mock(wraps=subprocess)
        sandboxed_subprocess.run = self.dispatch
        sandboxed_subprocess.SubprocessError = subprocess.SubprocessError
        self.enterContext(mock.patch.dict(self.jobs.__globals__, {
            "HOME": str(fixture_home),
            "available": lambda: True,
            "installed": lambda: True,
            "subprocess": sandboxed_subprocess,
        }))

    def job(self, source, target):
        info = self.inspect(source)
        return {
            "op": "copy", "jobId": str(uuid4()), "path": str(source), "destination": str(target),
            "identity": info["identity"], "mountId": info["mountId"],
            "destinationMountId": self.inspect(target.parent)["mountId"],
        }

    def test_queued_job_survives_request_and_retry_starts_one_worker(self):
        source = self.make_file("source")
        target = self.base / "target"
        job = self.job(source, target)
        queued = self.submit(job)["job"]
        self.assertEqual(queued["status"], "queued")
        self.assertFalse(target.exists())
        self.assertEqual(self.submit(job)["job"], queued)
        self.dispatch.assert_called_once()
        command = self.dispatch.call_args.args[0]
        self.assertIn("--user", command)
        self.assertIn("--property=NoNewPrivileges=yes", command)
        self.assertEqual(command[-2:], ["worker", job["jobId"]])
        self.worker(job["jobId"])
        self.assertEqual(target.read_bytes(), source.read_bytes())
        completed = self.jobs()["jobs"][0]
        self.assertEqual(completed["status"], "succeeded")
        self.assertEqual(completed["bytes"], source.stat().st_size)
        self.assertEqual(self.submit(job)["job"], completed)
        self.dispatch.assert_called_once()

    def test_worker_preserves_a_destination_created_after_enqueue(self):
        source = self.make_file("source")
        target = self.base / "target"
        job = self.job(source, target)
        self.submit(job)
        target.write_bytes(b"created by another process")
        self.worker(job["jobId"])
        self.assertEqual(self.jobs()["jobs"][0]["status"], "failed")
        self.assertEqual(target.read_bytes(), b"created by another process")
        self.assertEqual(source.read_bytes(), b"fixture\n")

    def test_expired_queued_job_becomes_failed_without_creating_a_file(self):
        source = self.make_file("source")
        target = self.base / "target"
        job = self.job(source, target)
        self.submit(job)
        with self.history() as records:
            records[0]["created"] = 0
        receipt = self.jobs()["jobs"][0]
        self.assertEqual(receipt["status"], "failed")
        self.assertTrue(receipt["message"])
        self.assertFalse(target.exists())


if __name__ == "__main__":
    unittest.main()
