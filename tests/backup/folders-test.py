#!/usr/bin/env python3
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

ENTRY = Path(__file__).resolve().parents[2] / "deploy/backup/infra/folders.py"
SPEC = importlib.util.spec_from_file_location("folders", ENTRY)
folders = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(folders)


class FolderBackupTests(unittest.TestCase):
    def test_protected_overlap_and_mount_boundaries(self):
        for source, destination, mounts in (
            ("/etc", "/other", []),
            ("/work", "/work/repository", []),
            ("/work/child", "/work", []),
            ("/work", "/other", [{"target": "/work/bind"}]),
        ):
            with self.subTest(source=source, destination=destination), self.assertRaises(folders.FolderBackupError):
                folders.assert_source_tree(source, destination, mounts)
        folders.assert_source_tree("/work", "/other", [{"target": "/work"}, {"target": "/workspace/other"}])

    def test_pins_directory_without_following_links(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp, "source")
            directory.mkdir()
            link = directory.parent / "link"
            link.symlink_to(directory, target_is_directory=True)
            with self.assertRaises(folders.FolderBackupError), folders.open_path(str(link)):
                self.fail("linked source opened")
            with folders.open_path(str(directory)) as fd:
                directory.rename(directory.parent / "original")
                directory.mkdir()
                with self.assertRaisesRegex(folders.FolderBackupError, "backup_path_changed"):
                    folders.assert_same_path(str(directory), fd)

    def test_metadata_parser_handles_partial_lines_and_excludes(self):
        parser = folders.BackupSummary()
        parser.feed(b'{"message_type":"status"}\n{"message_type":"sum')
        parser.feed(b'mary","snapshot_id":"sample","data_added_packed":20}\n')
        self.assertEqual(parser.summary["data_added_packed"], 20)
        self.assertEqual(folders.valid_excludes([".cache", "*.tmp"]), [".cache", "*.tmp"])
        with self.assertRaises(folders.FolderBackupError):
            folders.valid_excludes(["invalid\n"])

    def test_repository_id_mismatch_stops_before_backup(self):
        mismatched = "a" * 64
        with mock.patch.object(folders, "bounded", return_value=(0, json.dumps({"id": mismatched}).encode())):
            with self.assertRaisesRegex(folders.FolderBackupError, "backup_repository_identity"):
                folders.repo_id([], (), "b" * 64)

    @unittest.skipUnless(os.environ.get("NEXORA_TEST_RESTIC"), "set NEXORA_TEST_RESTIC to a disposable Restic binary")
    def test_encrypted_backup_and_restore_with_device_identity_fixture(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "folder"
            destination = root / "volume"
            repo = destination / "repo"
            secrets = root / "secrets"
            key = secrets / "fixture"
            for directory in (source, destination, secrets):
                directory.mkdir(mode=0o700)
            key.write_text("disposable test passphrase\n")
            key.chmod(0o600)
            (source / "keep.txt").write_text("fixture content")
            (source / ".cache").write_text("not included")
            binary = os.environ["NEXORA_TEST_RESTIC"]
            options = [binary, "--no-cache", "--password-file", str(key), "--repo", str(repo)]
            source_identity = {"uuid": "source", "fstype": "ext4", "fsroot": "/"}
            destination_identity = {"uuid": "destination", "fstype": "ext4", "fsroot": "/"}
            job = {
                "id": "test", "source": str(source), "destination": str(destination),
                "repository": "repo", "password_file": str(key),
                "source_identity": source_identity, "destination_identity": destination_identity,
                "excludes": [".cache"],
            }
            stages = []
            with (mock.patch.object(folders, "SECRET_DIR", str(secrets)), mock.patch.object(folders, "RESTIC", binary),
                  mock.patch.object(folders, "protected_directory"), mock.patch.object(folders, "safe_repository_tree"),
                  mock.patch.object(folders, "mount_identity_fd", return_value=destination_identity),
                  mock.patch.object(folders, "assert_identity", side_effect=lambda _, expected, *args, **kwargs: expected),
                  mock.patch.object(folders.os, "fstat", side_effect=self.adapt_owner(key, destination))):
                repository_id = folders.initialize_folder_repository(job)
                self.assertEqual(repository_id, json.loads(subprocess.check_output([*options, "cat", "config"]))["id"])
                self.assertEqual(json.loads((repo / ".nexora-repository").read_text())["repository_id"], repository_id)
                with self.assertRaisesRegex(folders.FolderBackupError, "backup_repository_exists"):
                    folders.initialize_folder_repository(job)
                job["repository_id"] = repository_id
                result = folders.run_folder(job, lambda stage, transferred=None: stages.append(stage))
                self.assertTrue(result["verified"])
                self.assertEqual(stages, ["checking_destination", "backing_up", "verifying"])
                self.assertTrue(folders.verify_folder(job, lambda _: None)["verified"])
            target = root / "restored"
            subprocess.run([*options, "restore", result["artifact"], "--target", str(target)],
                           check=True, capture_output=True)
            self.assertEqual([item.read_text() for item in target.rglob("keep.txt")], ["fixture content"])
            self.assertFalse(list(target.rglob(".cache")))

    @staticmethod
    def adapt_owner(*paths):
        fstat = os.fstat
        inodes = {path.stat().st_ino for path in paths}

        def fixture(fd):
            result = fstat(fd)
            if result.st_ino not in inodes:
                return result
            fields = list(result)
            fields[4] = 0
            return os.stat_result(fields)

        return fixture


if __name__ == "__main__":
    unittest.main()
