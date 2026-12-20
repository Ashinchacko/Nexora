"""Offline fixtures for mount-root permissions and installer handoff."""

from contextlib import ExitStack, redirect_stderr, redirect_stdout
import io
import json
import os
from pathlib import Path
from types import SimpleNamespace
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "storage"))
import pool
import stage
import storage_access as access


class StorageAccessTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))

    def test_visible_and_unprotected_names_only(self):
        for name in ("Files", "My data", "L'été", "文書"):
            self.assertTrue(access.valid_folder(name), name)
        for name in ("", ".", "..", "../Files", "a\\b", " Files", "secret.PEM", "id_ed25519", "a\n", ".hidden", "a" * 256):
            self.assertFalse(access.valid_folder(name), name)

    def test_data_mount_path_constraints(self):
        for path in ("/Storage/main", "/mnt/General Storage", "/run/media/operator/pool"):
            self.assertTrue(access.valid_volume(path), path)
        for path in ("/", "/home/test", "/mnt2/data", "/Storage/../home", "/mnt//pool", "/srv/pool/"):
            self.assertFalse(access.valid_volume(path), path)

    def test_mount_checks_exact_root_type_mode_and_id(self):
        def fixture(target="/mnt/General\\040Storage", fs="btrfs", superopts="rw", mount_number=31):
            content = f"{mount_number} 1 0:1 / {target} rw - {fs} /dev/test {superopts}\n"
            return patch.object(access, "open", create=True, side_effect=lambda *args, **kwargs: io.StringIO(content))

        with patch.object(access, "mount_id", return_value=31), patch.object(access.os, "readlink", return_value="/mnt/General Storage"):
            with fixture():
                access.verify_mount(8, "/mnt/General Storage", 31)
                with self.assertRaises(access.AccessError):
                    access.verify_mount(8, "/mnt/General Storage", 32)
            for values in ({"target": "/mnt/Other"}, {"superopts": "ro"}, {"fs": "nfs"}, {"mount_number": 32}):
                with fixture(**values), self.assertRaises(access.AccessError):
                    access.verify_mount(8, "/mnt/General Storage", 31)

    def test_no_symlink_ancestors(self):
        real = self.root / "real"
        real.mkdir()
        link = self.root / "link"
        link.symlink_to(real)
        with access.open_directory(str(real)) as fd:
            self.assertEqual(os.fstat(fd).st_ino, real.stat().st_ino)
        with self.assertRaises(OSError), access.open_directory(str(link)):
            self.fail("A symlink was opened")

    def test_write_probe_performs_operations_and_leaves_no_files(self):
        sentinel = self.root / "kept.txt"
        sentinel.write_text("Existing data")
        with access.open_directory(str(self.root)) as fd:
            access.verify_operations(fd)
        self.assertEqual(list(self.root.iterdir()), [sentinel])
        self.assertEqual(sentinel.read_text(), "Existing data")

    def test_probe_drops_privileges_before_reopening_and_rejects_changed_mount(self):
        account = SimpleNamespace(pw_name="paired", pw_uid=1234, pw_gid=1001)
        for mid, status in ((31, 0), (32, 1)):
            actions = []
            with self.subTest(mid=mid), ExitStack() as stack:
                stack.enter_context(patch.object(access.os, "fork", return_value=0))
                for method in ("initgroups", "setgid", "setuid"):
                    stack.enter_context(patch.object(access.os, method,
                                                    side_effect=lambda *args, key=method: actions.append((key, args))))
                stack.enter_context(patch.object(access.os, "_exit", side_effect=SystemExit(status)))
                stack.enter_context(patch.object(access, "mount_id", return_value=mid))
                write = stack.enter_context(patch.object(access, "verify_operations",
                                                         side_effect=lambda fd: actions.append(("probe", ()))))
                with redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                    access.probe(str(self.root), 31, account)
                access.os._exit.assert_called_once_with(status)
                self.assertEqual(actions[:3], [("initgroups", ("paired", 1001)), ("setgid", (1001,)),
                                               ("setuid", (1234,))])
                self.assertEqual(write.call_count, int(mid == 31))

    def test_failed_probe_cleans_its_staging(self):
        with access.open_directory(str(self.root)) as fd, patch.object(access.os, "rename", side_effect=PermissionError):
            with self.assertRaises(PermissionError):
                access.verify_operations(fd)
        self.assertEqual(list(self.root.iterdir()), [])

    def test_mount_identity_rejects_unsafe_or_changed_filesystems(self):
        row = dict(target="/Storage/main", fstype="btrfs", uuid="72108d8c-95d2-4a97-a462-f769e7666e92",
                   id="31", fsroot="/main_pool", options="rw,subvol=/main_pool")

        def table(*rows):
            return patch.object(access, "_tool", return_value=json.dumps({"filesystems": list(rows)}))

        with table(row):
            self.assertEqual(access.mount_identity(row["target"], 31), (row["uuid"], "/main_pool"))
        for change in (dict(target="/Storage/other"), dict(id=32), dict(uuid=None), dict(uuid="bad"),
                       dict(fstype="nfs"), dict(fstype="ext4"), dict(options="ro"), dict(options="rw,noacl"),
                       dict(options="rw,degraded"), dict(fsroot=None)):
            with self.subTest(change=change), table({**row, **change}), self.assertRaises(access.AccessError):
                access.mount_identity(row["target"], 31)
        for rows in ([], [row, row], [row, {**row, "target": "/", "id": 5, "fsroot": "/@"}],
                     [row, {**row, "target": "/mnt/alias", "id": 6}]):
            with table(*rows), self.assertRaises(access.AccessError):
                access.mount_identity(row["target"], 31)

    def test_opening_acl_mask_does_not_widen_other_grants(self):
        before = {"user:": "rwx", "user:1001": "rwx", "user:1003": "---", "group:": "rw-",
                  "group:12": "-wx", "mask:": "r-x", "other:": "--x"}
        after = access._with_user(before, 1003)
        self.assertEqual(after, {"user:": "rwx", "user:1001": "r-x", "user:1003": "rwx", "group:": "r--",
                                 "group:12": "--x", "mask:": "rwx", "other:": "--x"})
        self.assertEqual(access._with_user(after, 1003), after)

    def test_access_never_writes_on_incorrect_mount_or_subvolume(self):
        account = SimpleNamespace(pw_uid=1001)
        with patch.object(access, "DATA_ROOTS", (str(self.root),)), \
                patch.object(access, "_set_acl") as write, patch.object(access, "probe") as probe:
            # An ordinary directory is not a mount, even with its real mount ID.
            with access.open_directory(str(self.root)) as fd:
                mid = access.mount_id(fd)
            with self.assertRaises(access.AccessError):
                access.grant_root(str(self.root), mid, account, "fsid", "/pool")
            with patch.object(access, "verify_mount", return_value="ext4"):
                for identity in (("different", "/pool"), ("fsid", "/other")):
                    with patch.object(access, "mount_identity", return_value=identity), self.assertRaises(access.AccessError):
                        access.grant_root(str(self.root), mid, account, "fsid", "/pool")
            write.assert_not_called()
            probe.assert_not_called()

    def test_root_acl_probe_and_rollback_leave_existing_children_untouched(self):
        if not all(Path("/usr/bin", tool).exists() for tool in ("setfacl", "getfacl")):
            self.skipTest("The optional Arch ACL tooling is absent.")
        account = SimpleNamespace(pw_uid=os.getuid())
        for folder in ("Files", "data"):
            (self.root / folder).mkdir(mode=0o700)
            (self.root / folder / "kept.txt").write_text("unchanged")
        path = str(self.root)
        with ExitStack() as stack:
            fd = stack.enter_context(access.open_directory(path))
            # Only this scratch directory's ACL is real. No host mounts or privilege changes.
            access._tool("/usr/bin/setfacl", "-m", "d:u::rwx,d:g::r-x,d:o::---", "--", path)
            defaults = os.getxattr(path, "system.posix_acl_default")
            before = access.access_acl(fd)
            stack.enter_context(patch.object(access, "DATA_ROOTS", (path,)))
            stack.enter_context(patch.object(access, "verify_mount", return_value="btrfs"))
            stack.enter_context(patch.object(access, "mount_identity", return_value=("fsid", "/pool")))
            stack.enter_context(patch.object(access.os, "fstat", return_value=SimpleNamespace(st_uid=0, st_ino=256)))
            probe = stack.enter_context(patch.object(access, "probe", side_effect=access.AccessError("verification failed")))
            with self.assertRaisesRegex(access.AccessError, "verification failed"):
                access.grant_root(path, 31, account, "fsid", "/pool")
            self.assertEqual(access.access_acl(fd), before)
            probe.side_effect = None
            access.grant_root(path, 31, account, "fsid", "/pool")
            probe.assert_called_with(path, 31, account)
            self.assertEqual(access.access_acl(fd), access._with_user(before, account.pw_uid))
            self.assertEqual(os.getxattr(path, "system.posix_acl_default"), defaults)
            self.assertTrue(pool._directory(self.root, mounted=True))
            with self.assertRaises(pool.StorageError):
                pool._directory(self.root)
        self.assertEqual(sorted(os.listdir(path)), ["Files", "data"])
        for child in self.root.iterdir():
            self.assertEqual(child.stat().st_mode & 0o777, 0o700)
            self.assertEqual((child / "kept.txt").read_text(), "unchanged")

    def test_existing_pool_never_offers_access_even_with_paired_account(self):
        with patch.object(stage, "inspect_existing", return_value=True), patch.object(stage, "ask", return_value="keep"), \
                patch.object(stage, "offer_files_access") as offer, redirect_stdout(io.StringIO()):
            stage.configure("paired-user")
        offer.assert_not_called()

    def test_fresh_pool_access_requires_explicit_consent_and_uses_paired_user(self):
        account = SimpleNamespace(pw_uid=1234)
        with patch.object(access, "account_for", return_value=account) as lookup, \
                patch.object(stage, "_mounted", return_value=99), patch.object(access, "grant_root") as grant, redirect_stdout(io.StringIO()):
            with patch.object(stage, "ask", return_value=""):
                stage.offer_files_access("fresh-fsid", "paired-user")
            grant.assert_not_called()
            with patch.object(stage, "ask", return_value="yes"):
                stage.offer_files_access("fresh-fsid", "paired-user")
            lookup.assert_called_with("paired-user")
            grant.assert_called_once_with("/Storage/main", 99, account, "fresh-fsid", "/main_pool")


if __name__ == "__main__":
    unittest.main()
