"""Exercise the optional storage wizard with no real discovery or device I/O."""
import contextlib
import io
import sys
import unittest
from dataclasses import replace
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy" / "storage"))
import stage
from common import StorageError
from inventory import Disk


def drive(letter):
    return Disk(
        path=f"/dev/sd{letter}", model="Test disk", serial=f"test-{letter}",
        size=1000 * 1024**3, signatures=(), mounts=(), reasons=(),
        identity=(f"test-{letter}",),
    )


class StorageStageTest(unittest.TestCase):
    def setUp(self):
        self.disks = [drive(letter) for letter in "bcde"]
        self.output = self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.enterContext(contextlib.redirect_stderr(io.StringIO()))
        # A newly added external command must fail the fixture before launch.
        self.enterContext(patch("subprocess.Popen", side_effect=AssertionError("Unexpected host command")))
        self.pending = self.enterContext(patch.object(stage.os.path, "lexists", return_value=False))
        self.discover = self.enterContext(patch.object(stage, "discover", return_value=self.disks))
        self.existing = self.enterContext(patch.object(stage, "inspect_existing", return_value=False))
        self.ask = self.enterContext(patch.object(stage, "ask"))
        self.validate = self.enterContext(patch.object(stage, "validate_profile", autospec=True))
        self.format = self.enterContext(patch.object(stage, "format_pool", autospec=True))

    def run_wizard(self, *answers):
        self.ask.side_effect = answers
        stage.configure()

    def cancelled(self, *answers):
        try:
            self.run_wizard(*answers)
        except StorageError:
            pass
        self.format.assert_not_called()

    def test_skip(self):
        self.run_wizard("s")
        self.format.assert_not_called()

    def test_pending_attempt_stops_new_selection(self):
        self.pending.return_value = True
        with self.assertRaises(StorageError):
            self.run_wizard()
        self.discover.assert_not_called()
        self.format.assert_not_called()

    def test_keep_existing_pool_without_discovery(self):
        self.existing.return_value = True
        self.run_wizard("keep")
        self.discover.assert_not_called()
        self.format.assert_not_called()

    def test_no_or_one_eligible_disk_never_reaches_format(self):
        for count in (0, 1):
            with self.subTest(eligible=count):
                self.discover.return_value = [
                    disk if i < count else replace(disk, reasons=("operating system",), mounts=("/",))
                    for i, disk in enumerate(self.disks)
                ]
                self.cancelled("1", "1 2")
                self.validate.assert_not_called()

    def test_existing_signatures_require_complete_force_confirmation(self):
        signed = replace(self.disks[0], signatures=("/dev/sdb ext4",))
        self.discover.return_value = [signed, *self.disks[1:]]
        self.cancelled("1", "1 2", "yes")
        self.assertIn("/dev/sdb ext4", self.output.getvalue())
        self.cancelled("1", "1 2", "FORMAT raid1 /dev/sdb")
        self.run_wizard("1", "1 2", "FORMAT raid1 /dev/sdb /dev/sdc")
        self.format.assert_called_once()
        self.assertEqual([signed, self.disks[1]], list(self.format.call_args.args[1]))

    def test_exact_selection_and_confirmation(self):
        for mode, choice, count in (("raid1", "1", 2), ("raid1", "1", 3), ("raid10", "10", 4)):
            with self.subTest(mode=mode, count=count):
                self.format.reset_mock()
                self.validate.reset_mock()
                self.discover.reset_mock()
                selected = self.disks[:count]
                numbers = " ".join(str(i + 1) for i in range(count))
                phrase = "FORMAT " + mode + " " + " ".join(d.path for d in selected)
                self.run_wizard(choice, numbers, phrase)
                self.assertGreaterEqual(self.discover.call_count, 2)
                self.validate.assert_called_once()
                self.assertEqual(mode, self.validate.call_args.args[0])
                self.assertEqual(selected, list(self.validate.call_args.args[1]))
                self.format.assert_called_once()
                actual_mode, disks = self.format.call_args.args
                self.assertEqual(mode, actual_mode)
                self.assertEqual(selected, list(disks))

    def test_fresh_inventory_after_confirmation_before_format(self):
        def confirm(prompt):
            self.assertIn("FORMAT raid1 /dev/sdb /dev/sdc", prompt)
            self.assertIn(stage.WARNING, self.output.getvalue())
            self.discover.assert_called_once()
            self.format.assert_not_called()
            return "FORMAT raid1 /dev/sdb /dev/sdc"

        answers = iter(("1", "1 2"))
        self.ask.side_effect = lambda prompt: next(answers, None) or confirm(prompt)
        def checking_format(mode, disks):
            self.validate.assert_called_once()
            self.assertGreaterEqual(self.discover.call_count, 2)
        self.format.side_effect = checking_format
        stage.configure()
        self.format.assert_called_once()

    def test_nonconsecutive_selection_does_not_expand_to_all_drives(self):
        self.run_wizard("1", "1 3", "FORMAT raid1 /dev/sdb /dev/sdd")
        self.format.assert_called_once()
        self.assertEqual([self.disks[0], self.disks[2]], list(self.format.call_args.args[1]))

    def test_reject_bad_drive_numbers(self):
        for selection in ("1 1", "0 1", "1 5", "-1 2", "1 /dev/sdc"):
            with self.subTest(selection=selection):
                with self.assertRaises(StorageError):
                    self.run_wizard("1", selection)
                self.format.assert_not_called()

    def test_insufficient_and_invalid_profile_counts(self):
        for mode, selection in (("1", "1"), ("10", "1 2 3")):
            with self.subTest(mode=mode):
                with self.assertRaises(StorageError):
                    self.run_wizard(mode, selection)
                self.format.assert_not_called()

    def test_profile_failure_never_reaches_format(self):
        self.validate.side_effect = StorageError("unsupported member layout")
        with self.assertRaises(StorageError):
            self.run_wizard("1", "1 2", "FORMAT raid1 /dev/sdb /dev/sdc")
        self.format.assert_not_called()

    def test_pool_appeared_after_confirmation(self):
        self.existing.side_effect = [False, True]
        with self.assertRaises(StorageError):
            self.run_wizard("1", "1 2", "FORMAT raid1 /dev/sdb /dev/sdc")
        self.format.assert_not_called()

    def test_confirmation_must_match_mode_case_and_every_path(self):
        for answer in ("", "cancel", "yes", "format raid1 /dev/sdb /dev/sdc",
                       "FORMAT raid10 /dev/sdb /dev/sdc", "FORMAT raid1 /dev/sdb",
                       "FORMAT raid1 /dev/sdb /dev/sdd", "FORMAT raid1 /dev/sdb /dev/sdc /dev/sdd"):
            with self.subTest(answer=answer):
                self.cancelled("1", "1 2", answer)

    def test_device_changed_after_confirmation(self):
        for changes in ({"identity": ("replacement",)}, {"reasons": ("now protected",)},
                        {"mounts": ("/new",)}, {"signatures": ("new signature",)}):
            with self.subTest(changes=changes):
                changed = [replace(self.disks[0], **changes), *self.disks[1:]]
                self.discover.side_effect = [self.disks, changed]
                with self.assertRaises(StorageError):
                    self.run_wizard("1", "1 2", "FORMAT raid1 /dev/sdb /dev/sdc")
                self.format.assert_not_called()

    def test_selected_device_removed_before_format(self):
        self.discover.side_effect = [self.disks, self.disks[1:]]
        with self.assertRaises(StorageError):
            self.run_wizard("1", "1 2", "FORMAT raid1 /dev/sdb /dev/sdc")
        self.format.assert_not_called()


if __name__ == "__main__":
    unittest.main()
