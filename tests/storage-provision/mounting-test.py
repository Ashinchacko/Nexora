"""Fixtures for configurable Btrfs mount verification; no host mounts or disks."""

from contextlib import ExitStack, nullcontext
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

root = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(root / "deploy" / "storage-provision"), str(root / "deploy" / "storage")]
from common import StorageError
import mounting


UUID = "12345678-1234-1234-1234-123456789abc"
PLAN = {"target": "/Storage/Media", "label": "Media", "subvolume": "files", "profile": "single", "account": "arch"}


def volume_info(count=1):
    return f"Label: 'Media' uuid: {UUID}\nTotal devices {count} FS bytes used 512\n" + "".join(
        f"  devid {index} size 1000 used 512 path /dev/sd{chr(96 + index)}\n" for index in range(1, count + 1)
    )


class MountVerificationTest(unittest.TestCase):
    def test_single_metadata_is_duplicated(self):
        usage = " Device missing: 0\nData,single: Size:512\nMetadata,DUP: Size:512\n"
        with patch.object(mounting, "run", side_effect=[volume_info(), usage]):
            mounting._verify_pool(Path("/Storage/Media"), PLAN, UUID, {"/dev/sda"})

    def test_raid_profiles_match_both_allocation_classes(self):
        for profile, count in (("raid0", 1), ("raid0", 2), ("raid1", 2), ("raid10", 3), ("raid10", 4)):
            paths = {f"/dev/sd{chr(97 + index)}" for index in range(count)}
            usage = f" Device missing: 0\nData,{profile}: Size:512\nMetadata,{profile}: Size:512\n"
            with self.subTest(profile=profile), patch.object(mounting, "run", side_effect=[volume_info(count), usage]):
                mounting._verify_pool(Path("/Storage/Media"), {**PLAN, "profile": profile}, UUID, paths)

    def test_mixed_or_missing_allocation_is_rejected(self):
        for usage in (
            "Device missing: 512\nData,single: Size:512\nMetadata,DUP: Size:512\n",
            "Device missing: 0\nData,single: Size:512\nMetadata,DUP: Size:512\nMetadata,single: Size:10\n",
        ):
            with patch.object(mounting, "run", side_effect=[volume_info(), usage]), self.assertRaises(StorageError):
                mounting._verify_pool(Path("/Storage/Media"), PLAN, UUID, {"/dev/sda"})

    def test_unexpected_device_rejected(self):
        with patch.object(mounting, "run", return_value=volume_info()), self.assertRaises(StorageError):
            mounting._verify_pool(Path("/Storage/Media"), PLAN, UUID, {"/dev/sdb"})

    def test_fstab_protects_child_mounts_and_aliases(self):
        target = Path("/Storage/Media")
        mounting._fstab_conflict(b"UUID=other /Storage/Other ext4 rw 0 0\n", target, "Media", UUID)
        for entry in (
            b"UUID=other /Storage/Media/nested ext4 rw 0 0\n",
            b"UUID=other /Storage/./Media ext4 rw 0 0\n",
            b"UUID=other /Storage/Med\\151a ext4 rw 0 0\n",
            b"LABEL=Media /elsewhere ext4 rw 0 0\n",
            b"LABEL=media /elsewhere ext4 rw 0 0\n",
            b"UUID=other /Storage/media ext4 rw 0 0\n",
            f"UUID={UUID.upper()} /elsewhere btrfs rw 0 0\n".encode(),
        ):
            with self.subTest(entry=entry), self.assertRaises(StorageError):
                mounting._fstab_conflict(entry, target, "Media", UUID)

    def test_access_probe_writes_renames_deletes_only_under_expected_identity(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            info = path.stat()
            import subprocess
            command = [sys.executable, "-I", "-B", "-c", mounting.PROBE, temp, str(info.st_dev), str(info.st_ino)]
            subprocess.run(command, check=True)
            self.assertEqual(os.listdir(temp), [])
            failed = subprocess.run([*command[:-1], str(info.st_ino + 1)], capture_output=True)
            self.assertNotEqual(failed.returncode, 0)
            self.assertEqual(os.listdir(temp), [])

    def test_preflight_rejects_relative_target_before_host_queries(self):
        with patch.object(mounting, "run") as run, self.assertRaises(StorageError):
            mounting.check_target({**PLAN, "target": "/Storage/../other"})
        run.assert_not_called()

    def test_discover_occupied_names_and_reject_a_case_insensitive_collision(self):
        fstab = b"UUID=old /Storage/Persistent btrfs defaults 0 0\nLABEL=Offline /other ext4 defaults 0 0\n"
        with tempfile.TemporaryDirectory() as temp, ExitStack() as stack:
            root = Path(temp)
            (root / "mEdia").mkdir()
            stack.enter_context(patch.object(mounting, "STORAGE", root))
            stack.enter_context(patch.object(mounting.pool, "_mounts", return_value=[{"target": str(root / "Current" / "nested")}]))
            stack.enter_context(patch.object(mounting.pool, "_inventory", return_value=[{"label": "Detected"}]))
            live_fstab = fstab.replace(b"/Storage/", f"{root}/".encode())
            stack.enter_context(patch.object(mounting.pool, "_read_fstab", return_value=(live_fstab, None)))
            stack.enter_context(patch.object(mounting, "_local_account"))
            self.assertEqual(mounting.name_conflicts(), {
                "media": "directory", "current": "mount", "detected": "label", "persistent": "fstab", "offline": "fstab",
            })
            with self.assertRaisesRegex(StorageError, "directory or file"):
                mounting.check_target({**PLAN, "target": str(root / "Media")})

    def test_reuse_requires_exact_retired_path_and_preserves_existing_data(self):
        with tempfile.TemporaryDirectory() as temp, ExitStack() as stack:
            root = Path(temp)
            retired = root / "Media"
            retired.mkdir(mode=0o700)
            known = {str(retired)}
            stack.enter_context(patch.object(mounting, "STORAGE", root))
            mounts = stack.enter_context(patch.object(mounting.pool, "_mounts", return_value=[]))
            labels = stack.enter_context(patch.object(mounting.pool, "_inventory", return_value=[]))
            fstab = stack.enter_context(patch.object(mounting.pool, "_read_fstab", return_value=(b"", None)))
            stack.enter_context(patch.object(mounting, "_local_account"))
            stack.enter_context(patch.object(mounting, "run"))
            plan = {**PLAN, "target": str(retired)}

            with self.assertRaisesRegex(StorageError, "directory or file"):
                mounting.check_target(plan)
            with self.assertRaisesRegex(StorageError, "directory or file"):
                mounting.check_target({**plan, "target": str(root / "media")}, known)
            mounting.check_target(plan, known)
            identity = retired.stat().st_ino
            mounting._ensure_empty_target(retired, reuse=True)
            self.assertEqual(retired.stat().st_ino, identity)
            self.assertEqual(retired.stat().st_mode & 0o777, 0)
            retired.chmod(0o700)
            with self.assertRaisesRegex(StorageError, "filesystem uses"):
                mounting.check_target(plan, known, labels={"MEDIA"})
            labels.return_value = [{"label": "media"}]
            self.assertEqual(mounting.name_conflicts(known)["media"], "label")
            labels.return_value = []
            fstab.return_value = (f"UUID=old {retired} btrfs defaults 0 0\n".encode(), None)
            self.assertEqual(mounting.name_conflicts(known)["media"], "fstab")
            fstab.return_value = (b"", None)
            mounts.return_value = [{"target": str(retired / "nested")}]
            self.assertEqual(mounting.name_conflicts(known)["media"], "mount")
            mounts.return_value = []
            data = retired / "keep.txt"
            data.write_text("keep")
            with self.assertRaisesRegex(StorageError, "empty and safe"):
                mounting.check_target(plan, known)
            with self.assertRaisesRegex(StorageError, "contains data"):
                mounting._ensure_empty_target(retired, reuse=True)
            self.assertEqual(data.read_text(), "keep")
            linked = root / "Link"
            linked.symlink_to(retired)
            self.assertEqual(mounting.name_conflicts({str(linked)})["link"], "unsafe_directory")

    def test_persistence_keeps_unrelated_entries_and_verifies_mount(self):
        self._exercise_persistence(fail=False)

    def test_permission_failure_restores_fstab_and_preserves_backup(self):
        self._exercise_persistence(fail=True)

    def _exercise_persistence(self, fail):
        original = b"UUID=old /home ext4 defaults 0 2\n"
        with tempfile.TemporaryDirectory() as temp, ExitStack() as stack:
            path = Path(temp)
            fstab = path / "fstab"
            fstab.write_bytes(original)
            pool = mounting.pool
            stack.enter_context(patch.object(pool, "FSTAB", fstab))
            stack.enter_context(patch.object(pool, "RUNTIME", path))
            stack.enter_context(patch.object(pool, "_mounts", return_value=[]))
            stack.enter_context(patch.object(pool, "_mounted", return_value="17"))
            stack.enter_context(patch.object(pool, "_new_mount", side_effect=lambda *_: nullcontext("17")))
            for function in ("_verify_pool", "_verify_subvolume", "_ensure_empty_target", "run"):
                stack.enter_context(patch.object(mounting, function))
            stack.enter_context(patch.object(mounting, "_member_set", return_value={"/dev/sda"}))
            verify = stack.enter_context(patch.object(mounting, "_configure_access"))
            stack.enter_context(patch.object(mounting.os, "statvfs", return_value=os.statvfs(temp)))
            stages = []
            if fail:
                verify.side_effect = StorageError("disposable access failure")
                with self.assertRaisesRegex(StorageError, "disposable access failure"):
                    mounting.complete_mount(PLAN, UUID, ["/dev/sda"], stages.append)
                self.assertEqual(fstab.read_bytes(), original)
                self.assertEqual(stages, ["subvolume", "fstab", "mount", "permissions"])
            else:
                result = mounting.complete_mount(PLAN, UUID, ["/dev/sda"], stages.append)
                self.assertGreater(result["total"], 0)
                self.assertEqual(result["data_path"], "/Storage/Media/data")
                self.assertTrue(fstab.read_bytes().startswith(original))
                self.assertIn(f"UUID={UUID} /Storage/Media btrfs ".encode(), fstab.read_bytes())
                self.assertEqual(stages, ["subvolume", "fstab", "mount", "permissions", "verify"])
            backup, = tuple(path.glob("fstab.nexora-backup-*"))
            self.assertEqual(backup.read_bytes(), original)


if __name__ == "__main__":
    unittest.main()
