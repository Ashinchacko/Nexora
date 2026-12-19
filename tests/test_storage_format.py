"""Formatting boundary tests. No external processes or device access."""
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
from pathlib import Path
import sys
import unittest
from unittest.mock import patch, Mock
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy/storage"))
import stage
from common import StorageError


class FormatTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(redirect_stderr(StringIO()))
        self.enterContext(redirect_stdout(StringIO()))
        self.enterContext(patch("subprocess.Popen", side_effect=AssertionError))
        for key in ("record_intent", "verify_device", "PENDING", "run", "revalidate", "create_mount"):
            setattr(self, key, self.enterContext(patch.object(stage, key)))
        self.disks = [Mock(path=p, signatures=()) for p in ("test-a", "test-b")]

    def test_force_only_for_signatures(self):
        for signed in (False, True):
            self.disks[0].signatures = ("ext4",) if signed else ()
            with patch.object(stage, "read_members", return_value=str(uuid4())):
                stage.format_pool("raid1", self.disks)
            args = self.run.call_args.args
            self.assertEqual("-f" in args, signed)
            self.assertEqual(args[-2:], ("test-a", "test-b"))
        self.assertEqual(self.PENDING.unlink.call_count, 2)

    def test_final_device_change(self):
        self.verify_device.side_effect = StorageError("replaced")
        with self.assertRaises(StorageError):
            stage.format_pool("raid1", self.disks)
        self.run.assert_not_called()
        self.PENDING.unlink.assert_called_once()

    def test_failed_format_leaves_intent(self):
        self.run.side_effect = StorageError("mkfs failed")
        with self.assertRaises(StorageError):
            stage.format_pool("raid1", self.disks)
        self.run.assert_called_once()
        self.PENDING.unlink.assert_not_called()
        self.create_mount.assert_not_called()

    def test_reject_inconsistent_members(self):
        def fields(fsid, member):
            return f"TYPE=btrfs\nLABEL=General_Storage\nUUID={fsid}\nUUID_SUB={member}"
        fsid, member = uuid4(), uuid4()
        for other in (fields(uuid4(), uuid4()), fields(fsid, member)):
            self.run.side_effect = ["", fields(fsid, member), other]
            with self.assertRaises(StorageError):
                stage.read_members(["test-a", "test-b"])
