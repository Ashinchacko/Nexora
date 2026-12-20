#!/usr/bin/env python3
"""Replication fixtures use an isolated directory and synthetic Btrfs replies."""
import contextlib
import importlib.util
import os
import pathlib
import subprocess
import tempfile
import unittest
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("replication", ROOT / "deploy/backup/infra/replication.py")
replication = importlib.util.module_from_spec(spec)
spec.loader.exec_module(replication)
SOURCE_UUID = "11223344-0012-3344-1234-334455667788"
DESTINATION_UUID = "99887766-0012-3344-1234-334455667788"


def job():
    return {
        "id": "root", "source": "/", "destination": "/mnt/fixture",
        "source_identity": {"fstype": "btrfs", "uuid": SOURCE_UUID, "fsroot": "/@"},
        "destination_identity": {"fstype": "btrfs", "uuid": DESTINATION_UUID, "fsroot": "/"},
    }


class ReplicationTests(unittest.TestCase):
    def test_ineligible_identity_and_destination_fail_before_open(self):
        cases = (
            ("source_identity", {"fstype": "ext4", "uuid": SOURCE_UUID, "fsroot": "/"}),
            ("destination_identity", {"fstype": "btrfs", "uuid": SOURCE_UUID, "fsroot": "/"}),
            ("destination_identity", {"fstype": "btrfs", "uuid": DESTINATION_UUID, "fsroot": "/vault"}),
            ("id", "../outside"),
        )
        for key, value in cases:
            with self.subTest(key=key, value=value), mock.patch.object(replication, "opened_mount") as open_mount:
                with self.assertRaises(replication.ReplicationError):
                    with replication.backup_store(job() | {key: value}, create=True):
                        self.fail("Ineligible destination mounted")
                open_mount.assert_not_called()

    def test_snapper_configuration_checks_exact_source_and_type(self):
        inventory = "config,subvolume\nphotos,/mnt/photos\nroot,/\n"
        settings = "key,value\nSUBVOLUME,/\nFSTYPE,btrfs\n"
        with mock.patch.object(replication, "command", side_effect=[inventory, settings]) as command:
            self.assertEqual(replication.snapper_configuration("/"), "root")
            self.assertIn("root", command.call_args.args[0])
        with mock.patch.object(replication, "command", side_effect=[inventory, settings.replace("btrfs", "ext4")]):
            with self.assertRaisesRegex(replication.ReplicationError, "snapper_configuration_required"):
                replication.snapper_configuration("/")

    def test_readonly_and_received_uuid_are_checked(self):
        listing = f"Name: snapshot\nUUID: {DESTINATION_UUID}\nReceived UUID: {SOURCE_UUID}\n"
        with mock.patch.object(replication, "command", side_effect=[listing, "ro=true\n"]):
            self.assertEqual(replication.snapshot_details(10), (DESTINATION_UUID, SOURCE_UUID))
        with mock.patch.object(replication, "command", side_effect=[listing, "ro=false\n"]):
            with self.assertRaisesRegex(replication.ReplicationError, "snapshot_is_writable"):
                replication.snapshot_details(10)

    def test_manifest_atomic_private_and_refuses_symlinks(self):
        with tempfile.TemporaryDirectory() as directory:
            fd = os.open(directory, replication.DIRECTORY_FLAGS)
            try:
                record = {"version": 1, "artifact": "snapshot-" + "a" * 32, "source_uuid": SOURCE_UUID, "snapshot": "23",
                          "source_filesystem": SOURCE_UUID, "source_fsroot": "/@", "destination_filesystem": DESTINATION_UUID}
                replication.write_manifest(fd, record)
                path = pathlib.Path(directory) / "latest.json"
                self.assertEqual(path.stat().st_mode & 0o777, 0o600)
                with mock.patch.object(replication.os, "fstat") as fake:
                    info = path.stat()
                    fake.return_value = type("RootMetadata", (), {"st_uid": 0, "st_mode": info.st_mode, "st_size": info.st_size})()
                    self.assertEqual(replication.read_manifest(fd), record)
                path.unlink()
                path.symlink_to("/etc/passwd")
                with self.assertRaises(OSError):
                    replication.read_manifest(fd)
                self.assertTrue(path.is_symlink())
            finally:
                os.close(fd)

    def test_artifact_publish_does_not_replace_existing_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            (root / "stage").mkdir()
            (root / "occupied").mkdir()
            fd = os.open(root, replication.DIRECTORY_FLAGS)
            try:
                with self.assertRaisesRegex(replication.ReplicationError, "atomic_publish_failed"):
                    replication.publish_artifact(fd, "stage", "occupied")
                self.assertTrue((root / "stage").is_dir())
                replication.publish_artifact(fd, "stage", "new")
                self.assertTrue((root / "new").is_dir())
                self.assertTrue((root / "occupied").is_dir())
            finally:
                os.close(fd)

    def test_missing_incremental_parent_falls_back_before_transfer(self):
        with contextlib.ExitStack() as stack, mock.patch.object(replication, "verify_artifact",
                side_effect=replication.ReplicationError("replication_received_uuid_mismatch")), \
                mock.patch.object(replication, "source_snapshot") as source:
            self.assertIsNone(replication.parent_snapshot(stack, 22, 11,
                {"artifact": "snapshot-" + "a" * 32, "snapshot": "14", "source_uuid": SOURCE_UUID},
                job()["source_identity"], "/"))
            source.assert_not_called()

    def test_pipeline_relays_actual_bytes_and_detects_failure(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = pathlib.Path(scratch)
            binary = root / "fake-btrfs"
            binary.write_text(
                "#!/usr/bin/python3\n"
                "import pathlib, sys\n"
                "if sys.argv[1] == 'send':\n"
                "    sys.stdout.buffer.write(b'x' * 150000)\n"
                "    sys.exit(1 if '-p' in sys.argv else 0)\n"
                "if sys.argv[1] == 'receive':\n"
                "    pathlib.Path('received').write_bytes(sys.stdin.buffer.read())\n"
            )
            binary.chmod(0o700)
            fd = os.open(root, replication.DIRECTORY_FLAGS)
            try:
                progress = mock.Mock()
                with mock.patch.object(replication, "BTRFS", str(binary)):
                    self.assertEqual(replication.pipeline(fd, fd, None, progress), 150000)
                    self.assertEqual((root / "received").read_bytes(), b"x" * 150000)
                    with self.assertRaisesRegex(replication.ReplicationError, "transfer_failed"):
                        replication.pipeline(fd, fd, fd, progress)
                self.assertTrue(progress.called)
            finally:
                os.close(fd)


if __name__ == "__main__":
    unittest.main()
