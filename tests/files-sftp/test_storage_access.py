"""Offline tests for dedicated Files directory setup and installer handoff."""

from contextlib import redirect_stdout
import io
import os
from pathlib import Path
from types import SimpleNamespace
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "storage"))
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

    def test_failed_probe_cleans_its_staging(self):
        with access.open_directory(str(self.root)) as fd, patch.object(access.os, "rename", side_effect=PermissionError):
            with self.assertRaises(PermissionError):
                access.verify_operations(fd)
        self.assertEqual(list(self.root.iterdir()), [])

    def test_existing_pool_never_offers_access_even_with_paired_account(self):
        with patch.object(stage, "inspect_existing", return_value=True), patch.object(stage, "ask", return_value="keep"), \
                patch.object(stage, "offer_files_access") as offer, redirect_stdout(io.StringIO()):
            stage.configure("paired-user")
        offer.assert_not_called()

    def test_fresh_pool_access_requires_explicit_consent_and_uses_paired_user(self):
        account = SimpleNamespace(pw_uid=1234)
        with patch.object(stage, "account_for", return_value=account) as lookup, \
                patch.object(stage, "_mounted", return_value=99), patch.object(stage, "grant") as grant:
            with patch.object(stage, "ask", return_value=""):
                stage.offer_files_access("fresh-fsid", "paired-user")
            grant.assert_not_called()
            with patch.object(stage, "ask", return_value="yes"):
                stage.offer_files_access("fresh-fsid", "paired-user")
            lookup.assert_called_with("paired-user")
            grant.assert_called_once_with("/Storage/main", 99, account, "Files")


if __name__ == "__main__":
    unittest.main()
