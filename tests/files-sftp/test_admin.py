"""No sudo, mounts, installer, real system manager, or changes outside the disposable fixture."""

import base64
import json
import os
from pathlib import Path
import pwd
import stat
import subprocess
import tempfile
import types
import unittest
from unittest import mock
from uuid import uuid4

DEPLOY = Path(__file__).resolve().parents[2] / "deploy"


def module(path):
    obj = types.ModuleType(path.name)
    exec(compile(path.read_bytes(), str(path), "exec"), vars(obj))
    return obj


def encoded(req):
    return base64.urlsafe_b64encode(json.dumps(req).encode()).decode().rstrip("=")


class AdminTest(unittest.TestCase):
    def setUp(self):
        if os.getuid() == 0:
            self.skipTest("Fixtures must use a non-root account.")
        self.scratch = Path(self.enterContext(tempfile.TemporaryDirectory(dir="/tmp", prefix="files-admin-")))
        self.data = self.scratch / "data"
        self.data.mkdir()
        self.admin = module(DEPLOY / "files-sftp/nexora-files-admin")
        self.f = self.admin.F = module(DEPLOY / "files-sftp/nexora-files")
        self.access = self.admin.A = module(DEPLOY / "storage/storage_access.py")
        self.admin.ROOT_UID = os.getuid()
        self.admin.HOMES = {"/home/fixture"}
        self.admin.STATE = str(self.scratch / "jobs")
        self.admin.STORAGE_LOCK = str(self.scratch / "lock")
        self.account = pwd.getpwuid(os.getuid())
        self.admin.enroll(self.account)
        self.admin.dispatch = mock.Mock()
        with self.f.pinned(str(self.data)) as fd:
            self.mid = self.f.mount_id(fd)
        self.f.configured_mounts = lambda: iter(())
        # Some runners use a bind-mounted /tmp. Simulate an ordinary writable tmpfs.
        separate = self.data.stat().st_dev != os.stat("/").st_dev
        row = dict(mount="/tmp" if separate else "/", mountId=self.mid,
                   fs="tmpfs" if separate else "ext4", readOnly=False, _subtree="/")
        self.f.mount_table = lambda: {self.mid: row}

    def make(self, name="source", data=b"hello"):
        target = self.data / name
        target.write_bytes(data)
        return target

    def request(self, op, source, destination=None, **kwargs):
        req = dict(jobId=str(uuid4()), op=op, path=str(source), mountId=self.mid)
        if destination:
            req.update(destination=str(destination), destinationMountId=self.mid)
        if op not in ("mkdir", "create", "grant_root"):
            req["identity"] = self.f.identity(source.lstat())
        return req | kwargs

    def submit(self, req):
        return self.admin.submit(self.account, self.admin.decode(encoded(req)))

    def finish(self, req, state="succeeded"):
        self.admin.worker(req["jobId"])
        job = self.admin.status(self.account, req["jobId"])
        self.assertEqual(job["status"], state, job)
        return job

    def run_job(self, req, state="succeeded"):
        self.assertEqual(self.submit(req)["status"], "queued")
        return self.finish(req, state)

    def test_structural_validation(self):
        request = self.request("delete", self.make())
        for extras in [dict(op="shell"), dict(jobId="../job"), dict(mountId=True), dict(jobId=5),
                       dict(command="true"), dict(ownerUid=0), dict(_parent="forged"), dict(path="../path"),
                       dict(op="chmod", mode="4777"), dict(op="chmod", mode="0755", fileMode="0600"),
                       dict(op="chown", ownerUid=True), dict(op="chown", ownerGid=-1), dict(op="copy",
                       destination="/tmp/new", destinationMountId=1, conflict="replace")]:
            with self.subTest(extras=extras), self.assertRaises(self.f.Failure):
                self.admin.decode(encoded(request | extras))
        for token in ("*", "a" * 21847, "bad-padding=", base64.urlsafe_b64encode(b'{"op":1,"op":2}').decode().rstrip("=")):
            with self.assertRaises(self.f.Failure):
                self.admin.decode(token)
        self.assertEqual(self.admin.decode(encoded(request)), request)

    def test_acl_widening_preserves_effective_access_and_default_rules(self):
        old = {"user:": "rwx", "group:": "rwx", "group:2002": "rwx", "user:1003": "-wx",
               "mask:": "r--", "other:": "---"}
        updated = self.admin.edit_acl(old, dict(aclType="user", aclId=1002, aclMode="-w-"))
        self.assertEqual(updated, {"user:": "rwx", "group:": "r-x", "group:2002": "r-x",
                                   "user:1003": "--x", "user:1002": "-w-", "mask:": "rw-", "other:": "---"})
        folder = self.data / "shared"
        folder.mkdir(mode=0o700)
        subprocess.run(["/usr/bin/setfacl", "-d", "-m", "u::rwx,g::r-x,o::---", str(folder)], check=True)
        defaults = os.getxattr(folder, "system.posix_acl_default")
        for mode in ("r-x", "rw-", None):
            req = self.request("acl", folder, aclType="group", aclId=os.getgid())
            if mode:
                req["aclMode"] = mode
            self.run_job(req)
            with self.f.pinned(str(folder)) as fd:
                self.assertEqual(self.access.access_acl(fd).get(f"group:{os.getgid()}"), mode)
            self.assertEqual(os.getxattr(folder, "system.posix_acl_default"), defaults)

    def test_acl_rejects_recursive_untyped_and_special_bit_permissions(self):
        base = self.request("acl", self.make(), aclType="group", aclId=os.getgid())
        for change in (dict(aclMode="rws"), dict(aclMode=""), dict(aclId=False),
                       dict(aclType="default"), dict(recursive=True)):
            with self.assertRaises(self.f.Failure):
                self.submit(base | change)
        self.run_job(base | dict(aclType="user", aclId=os.getuid(), aclMode="r-x"), "failed")

    def test_ordinary_command_cannot_submit_or_claim(self):
        for verb in ("worker", "submit", "enroll"):
            with self.assertRaises(self.f.Failure):
                self.admin.command([verb, str(uuid4())])
        self.assertTrue(self.admin.command(["capabilities"])["adminAvailable"])
        with self.assertRaises(FileNotFoundError):
            self.admin.command(["status", str(uuid4())])

    def test_enrollment_and_read_only_receipt_acl(self):
        req = self.request("create", self.data / "new")
        self.submit(req)
        root = Path(self.admin.STATE)
        folder = root / str(self.account.pw_uid)
        item = folder / req["jobId"]
        for path, acl in ((folder, "--x"), (item, "r--")):
            entries = subprocess.check_output(["/usr/bin/getfacl", "-acnpE", "--", str(path)], text=True)
            self.assertIn(f"user:{self.account.pw_uid}:{acl}", entries)
            self.assertIn("group::---", entries)
            self.assertIn("other::---", entries)
        self.assertNotIn("request", json.loads(item.read_text()))
        private = root / "private" / req["jobId"]
        self.assertEqual(stat.S_IMODE(private.stat().st_mode), 0o600)
        self.assertEqual(json.loads(private.read_text())["request"], req)
        with self.assertRaises(self.f.Failure):
            self.admin.status(mock.Mock(pw_uid=self.account.pw_uid, pw_name="another", pw_dir="/", pw_gid=1), req["jobId"])
        item.unlink()
        item.symlink_to(private)
        with self.assertRaises(OSError):
            self.admin.status(self.account, req["jobId"])

    def test_durable_receipt_idempotency_and_replay(self):
        path = self.make()
        req = self.request("delete", path)
        job = self.submit(req)
        self.assertEqual(self.submit(req), job)
        self.admin.dispatch.assert_called_once_with(req["jobId"])
        with self.assertRaises(self.f.Failure):
            self.submit(req | dict(path=str(self.data / "other")))
        self.assertTrue(path.exists())
        done = self.finish(req)
        self.assertFalse(path.exists())
        self.assertEqual(self.submit(req), done)
        with self.assertRaises(self.f.Failure):
            self.admin.worker(req["jobId"])
        self.assertEqual(self.admin.command(["status", req["jobId"]])["job"], done)

    def test_dispatch_fails_closed_and_stale_jobs_do_not_restart(self):
        path = self.make()
        req = self.request("delete", path)
        self.admin.dispatch.side_effect = subprocess.TimeoutExpired("systemd-run", 8)
        self.assertEqual(self.submit(req)["status"], "failed")
        with self.assertRaises(self.f.Failure):
            self.admin.worker(req["jobId"])
        self.assertTrue(path.exists())
        self.admin.dispatch.side_effect = None
        second = self.request("delete", path)
        start = self.submit(second)["created"]
        with mock.patch.object(self.admin.time, "time", return_value=start + 121):
            self.assertEqual(self.admin.status(self.account, second["jobId"])["code"], "interrupted")
            with self.assertRaises(self.f.Failure):
                self.admin.worker(second["jobId"])
        self.assertTrue(path.exists())

    def test_admission_limit_includes_queued_and_recovers_finished_slots(self):
        requests = [self.request("mkdir", self.data / str(i)) for i in range(4)]
        for req in requests[:3]:
            self.submit(req)
        with self.assertRaises(self.f.Failure) as failure:
            self.submit(requests[3])
        self.assertEqual(failure.exception.code, "busy")
        self.assertEqual(self.admin.dispatch.call_count, 3)
        self.finish(requests[0])
        self.run_job(requests[3])

    def test_running_receipt_distinguishes_worker_interruption(self):
        req = self.request("mkdir", self.data / "new")
        self.submit(req)
        uid = self.account.pw_uid
        with self.admin.directory(self.admin.STATE + "/" + str(uid)) as folder:
            task = self.admin.read(folder, req["jobId"])
            task.update(pid=os.getpid(), token="old-process-start-time")
            self.admin.save(folder, task, status="running")
        self.assertEqual(self.admin.status(self.account, req["jobId"])["status"], "interrupted")
        with self.assertRaises(self.f.Failure):
            self.admin.worker(req["jobId"])

    def test_system_worker_receives_only_uuid(self):
        admin = module(DEPLOY / "files-sftp/nexora-files-admin")
        ident = str(uuid4())
        with mock.patch.object(admin.subprocess, "run") as run:
            admin.dispatch(ident)
        argv, = run.call_args.args
        self.assertNotIn("--user", argv)
        self.assertEqual(argv[-3:], [admin.ENTRY, "worker", ident])
        self.assertEqual(run.call_args.kwargs["stdin"], subprocess.DEVNULL)
        self.assertEqual(run.call_args.kwargs["env"], admin.ENV)

    def test_protected_locations(self):
        for path in ("/", "/boot", "/usr/local/bin/nexora-files-admin", "/etc/sudoers", "/var/lib/nexora-files-admin",
                     "/root/foo", "/run/credentials", "/dev/sda", "/sys", "/proc", "/mnt", "/home/fixture", "/tmp",
                     "/data/pool/.snapshots/17", "/home/a/.ssh/authorized_keys", "/tmp/a/server.key",
                     "/Storage/main/nexora-immich/media", "/srv/NexoraBackups/a", "/tmp/control\nname"):
            with self.subTest(path=path), self.assertRaises(self.f.Failure):
                self.admin.valid_path(path)
        for path in ("/scratch", "/tmp/test", "/home/fixture/doc", "/Storage/temp/work", "/var/tmp/test", "/var/local/foo",
                     "/opt/scratch/test", "/etc/scratch/test"):
            self.admin.valid_path(path)

    def test_nested_credentials_links_mounts_and_special_files_block_tree(self):
        directory = self.data / "folder"
        directory.mkdir()
        original = self.make("folder/keep")
        for name, create in (("nexora-immich", lambda p: p.mkdir()), (".ssh", lambda p: p.mkdir()),
                             ("link", lambda p: p.symlink_to(original)), ("fifo", os.mkfifo),
                             ("hard", lambda p: os.link(original, p))):
            item = directory / name
            create(item)
            with self.subTest(name=name):
                self.run_job(self.request("delete", directory), "failed")
                self.assertTrue(original.exists())
            item.rmdir() if item.is_dir() else item.unlink()
        self.f.configured_mounts = lambda: iter([str(directory / "child")])
        with self.assertRaises(self.f.Failure):
            self.submit(self.request("delete", directory))

    def test_reject_subtree_aliases_and_snapshot_mounts(self):
        row = self.f.mount_table()[self.mid]
        row["_subtree"] = "/etc"
        with self.assertRaises(self.f.Failure):
            self.submit(self.request("create", self.data / "file"))
        row.update(fs="btrfs", _subtree="/renamed")
        real_stat = os.fstat

        def subvol_stat(fd):
            info = real_stat(fd)
            if os.readlink(self.f.proc(fd)) == row["mount"]:
                return mock.Mock(st_ino=256, st_dev=info.st_dev, st_mode=info.st_mode)
            return info

        snapshot = bytearray(504)
        snapshot[312] = 1
        with mock.patch.object(os, "fstat", side_effect=subvol_stat), \
                mock.patch.object(self.admin.fcntl, "ioctl", return_value=bytes(snapshot)) as ioctl, \
                self.f.pinned(str(self.data)) as fd:
            with self.assertRaises(self.f.Failure):
                self.admin.verify_mount(fd, self.mid, self.f.mount_table(), str(self.data))
            self.assertEqual(ioctl.call_args.args[1:], (0x81F8943C, bytes(504)))

    def test_special_bits_symlinks_and_unreviewed_destination_cannot_be_changed(self):
        path = self.make()
        path.chmod(0o4755)
        with self.assertRaises(self.f.Failure):
            self.submit(self.request("chmod", path, mode="0755"))
        path.chmod(0o600)
        alias = self.data / "alias"
        alias.symlink_to(path)
        with self.assertRaises(self.f.Failure):
            self.submit(self.request("delete", alias))
        destination = self.data / "dest"
        req = self.request("copy", path, destination)
        self.submit(req)
        destination.write_bytes(b"unreviewed")
        self.finish(req, "failed")
        self.assertEqual(destination.read_bytes(), b"unreviewed")

    def test_mount_disappearance_identity_and_parent_replacement(self):
        path = self.make()
        with self.assertRaises(self.f.Failure):
            self.submit(self.request("delete", path, mountId=self.mid + 1))
        self.f.mount_table()[self.mid]["readOnly"] = True
        with self.assertRaises(self.f.Failure):
            self.submit(self.request("delete", path))
        self.f.mount_table()[self.mid]["readOnly"] = False
        req = self.request("delete", path)
        self.submit(req)
        path.write_bytes(b"changed")
        self.finish(req, "failed")
        self.assertEqual(path.read_bytes(), b"changed")
        req = self.request("mkdir", self.data / "new")
        self.submit(req)
        self.data.rename(self.scratch / "original")
        self.data.mkdir()
        self.finish(req, "failed")
        self.assertFalse((self.data / "new").exists())

    def test_create_transfer_conflicts_and_recursive_permissions(self):
        root = self.data / "doc"
        self.run_job(self.request("mkdir", root, parentIdentity=self.f.identity(self.data.stat())))
        source = root / "a b.txt"
        self.run_job(self.request("create", source))
        source.write_bytes(b"the content")
        renamed = root / "renamed"
        self.run_job(self.request("rename", source, renamed))
        new = self.data / "new"
        job = self.run_job(self.request("copy", root, new))
        self.assertEqual(job["bytes"], len(b"the content"))
        self.assertEqual((new / "renamed").read_bytes(), b"the content")
        self.run_job(self.request("chmod", new, recursive=True, mode="0750", fileMode="0640"))
        self.assertEqual(stat.S_IMODE(new.stat().st_mode), 0o750)
        self.assertEqual(stat.S_IMODE((new / "renamed").stat().st_mode), 0o640)
        self.run_job(self.request("chown", new, recursive=True, ownerUid=os.getuid(), ownerGid=os.getgid()))
        self.assertEqual(self.submit(self.request("copy", root, new, conflict="skip"))["status"], "skipped")
        self.run_job(self.request("copy", root, new, conflict="keepBoth"))
        self.assertTrue((self.data / "new (1)" / "renamed").exists())
        self.run_job(self.request("move", renamed, new / "moved"))
        self.run_job(self.request("delete", new))
        self.assertFalse(new.exists())

    def test_cross_mount_move_verifies_published_inode_and_bytes_before_source_cleanup(self):
        # Simulate two mount IDs in scratch. The data copy, fsyncs, inode checks,
        # digest verification and source detach/remove run on real temporary files.
        destination = self.data / "other-volume"
        destination.mkdir()
        dst_mid = self.mid + 10000
        original_id, verify = self.f.mount_id, self.admin.verify_mount

        def mount_id(fd):
            return dst_mid if self.f.under(os.readlink(self.f.proc(fd)), str(destination)) else original_id(fd)

        def verify_mount(fd, mid, table, path):
            if mid == dst_mid:
                self.assertEqual(mount_id(fd), dst_mid)
            else:
                verify(fd, mid, table, path)

        self.f.mount_id = mount_id
        self.admin.verify_mount = verify_mount
        source = self.make("original", b"private data")
        target = destination / "copy"
        request = self.request("move", source, target, destinationMountId=dst_mid)
        self.run_job(request)
        self.assertFalse(source.exists())
        self.assertEqual(target.read_bytes(), b"private data")
        folder = self.data / "folder"
        folder.mkdir()
        with self.assertRaises(self.f.Failure):
            self.submit(self.request("move", folder, destination / "dir", destinationMountId=dst_mid))

        for action in ("replacement", "tamper"):
            source = self.make(action, b"keep original")
            target = destination / action
            req = self.request("move", source, target, destinationMountId=dst_mid)
            self.submit(req)
            publish = self.f.staged_publish

            def intercept(*args):
                publish(*args)
                if action == "replacement":
                    os.replace(self.make("substitute", b"keep original"), target)
                else:
                    target.write_bytes(b"altered bytes")

            with mock.patch.object(self.f, "staged_publish", side_effect=intercept):
                job = self.finish(req, "failed")
                self.assertEqual(job["code"], "partial")
            self.assertEqual(source.read_bytes(), b"keep original")

    def test_source_swap_after_final_check_is_restored_without_deleting_replacement(self):
        source = self.make()
        replacement = self.make("other", b"preserve")
        req = self.request("delete", source)
        self.submit(req)
        rename = self.f.rename

        def race(parent, name, dest, new, *args):
            if name == "source":
                os.replace(replacement, source)
            rename(parent, name, dest, new, *args)

        with mock.patch.object(self.f, "rename", side_effect=race):
            self.finish(req, "failed")
        self.assertEqual(source.read_bytes(), b"preserve")

    def test_grant_root_binds_mount_evidence_and_sudo_account(self):
        req = self.request("grant_root", "/Storage/temp")
        proof = dict(fsid=str(uuid4()), subvolume="/temp_pool", volume="12:256")
        with mock.patch.object(self.admin, "prepare", return_value=(None, None, proof)), \
                mock.patch.object(self.access, "grant_root") as grant:
            self.run_job(req)
            grant.assert_called_once_with(req["path"], self.mid, self.account, proof["fsid"], proof["subvolume"])
            with self.assertRaises(self.f.Failure):
                self.submit(req | dict(username="root"))
        with mock.patch.object(self.admin, "prepare", return_value=(None, None, proof | dict(fsid=str(uuid4())))), \
                mock.patch.object(self.access, "grant_root") as grant:
            with self.assertRaises(self.f.Failure):
                self.admin.perform(req, proof, self.account, lambda _: None)
            grant.assert_not_called()


if __name__ == "__main__":
    unittest.main()
