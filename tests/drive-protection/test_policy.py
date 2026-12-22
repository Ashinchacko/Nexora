"""Exercise protection transitions without accessing hardware or invoking shutdown."""

import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "drive-protection"))
from policy import admin_action, consume_shutdown, eligible_shutdown, evaluate, initial_state


def disk(at=1000, **changes):
    return {"name": "sda", "identity": "device-a", "model": "Example",
            "storage": ["General"], "status": "Healthy", "sampled_at": at, **changes}


class DriveProtectionPolicyTest(unittest.TestCase):
    def setUp(self):
        self.state = initial_state()

    def read(self, at, observation, boot="a", uptime=400, **kwargs):
        evaluate(self.state, observation if isinstance(observation, list) else [observation],
                 at, boot, uptime, **kwargs)

    def incident(self):
        incident, = self.state["incidents"].values()
        return incident

    def test_healthy_and_unknown_do_not_trigger(self):
        self.read(1000, disk())
        self.assertEqual(self.state["devices"]["device-a"]["risk"], "healthy")
        for reason in ("sleeping", "unsupported", "permission_denied", "collection_failed"):
            with self.subTest(reason=reason):
                self.read(1001, disk(1001, status="Failing", reason=reason))
                self.assertEqual(self.state["devices"]["device-a"]["risk"], "unknown")
                self.assertFalse(self.state["incidents"])

    def test_historic_and_growing_reallocation_only_notify(self):
        admin_action(self.state, "enable", None, 1000)
        for at, count, level in ((1000, 3, "low"), (1001, 4, "low"), (1002, 5, "medium")):
            self.read(at, disk(at, counters={"reallocated": count}))
            self.assertEqual(self.incident()["risk"], level)
            self.assertIsNone(eligible_shutdown(self.state, at + 120, "a", 520))
        self.assertEqual(self.incident()["revision"], 2)

    def test_distinct_increasing_samples_confirm_media_error(self):
        admin_action(self.state, "enable", None, 1000)
        for at, sample_at, count, level in ((1000, 1000, 1, "medium"), (1001, 1000, 2, "medium"),
                                             (1002, 1002, 2, "medium"), (1003, 1003, 3, "high")):
            self.read(at, disk(sample_at, counters={"uncorrectable": count}))
            self.assertEqual(self.incident()["risk"], level)
        self.assertEqual(self.incident()["shutdown_at"], 1123)

    def test_btrfs_and_interface_errors_do_not_authorize_shutdown(self):
        admin_action(self.state, "enable", None, 1000)
        for offset in (0, 1, 2, 3):
            at = 1000 + offset
            self.read(at, disk(at, counters={"crc": offset},
                               btrfs_errors={"corruption_errs": offset, "read_io_errs": offset}))
        self.assertEqual({row["risk"] for row in self.state["incidents"].values()}, {"medium"})
        self.assertIsNone(eligible_shutdown(self.state, 1200, "a", 520))

    def test_btrfs_evidence_does_not_depend_on_smart_sensor_support(self):
        self.read(1000, disk(994, status="Unavailable", reason="sleeping", btrfs_sampled_at=1000,
                             btrfs_errors={"read_io_errs": 2}))
        self.assertEqual(self.incident()["condition"], "btrfs_io")
        self.assertEqual(self.incident()["risk"], "low")

    def test_nvme_temperature_warning_is_not_media_failure(self):
        self.read(1000, disk(status="Failing", nvme_critical=2))
        self.assertEqual(self.incident()["risk"], "medium")
        self.read(1001, disk(1001, status="Failing", nvme_critical=4))
        self.assertEqual({row["risk"] for row in self.state["incidents"].values() if row["active"]}, {"high"})

    def test_uptime_and_freshness_govern_countdown(self):
        admin_action(self.state, "enable", None, 1000)
        self.read(1000, disk(status="Failing"), uptime=5)
        incident = self.incident()
        self.assertEqual(incident["storage"], ["General"])
        self.assertIsNone(incident["shutdown_at"])
        self.assertIsNone(eligible_shutdown(self.state, 1294, "a", 299))
        self.read(1295, disk(1295, status="Failing"), uptime=300)
        self.assertEqual(incident["shutdown_at"], 1415)
        self.assertIsNone(eligible_shutdown(self.state, 1414, "a", 419))
        self.assertIs(eligible_shutdown(self.state, 1415, "a", 420), incident)
        self.assertIsNone(eligible_shutdown(self.state, 2196, "a", 420))
        self.read(1415, disk(1415, status="Unavailable", reason="sleeping"), uptime=420)
        self.assertIsNone(eligible_shutdown(self.state, 1415, "a", 420))

    def test_ignore_survives_serialization_and_boot_restore_waits_again(self):
        admin_action(self.state, "enable", None, 1000)
        self.read(1000, disk(status="Failing"))
        key = self.incident()["id"]
        admin_action(self.state, "acknowledge", key, 1010)
        self.state = json.loads(json.dumps(self.state))
        self.read(2000, disk(2000, status="Failing"), boot="b")
        self.assertEqual(self.state["devices"]["device-a"]["risk"], "high")
        self.assertTrue(self.incident()["acknowledged"])
        self.assertIsNone(eligible_shutdown(self.state, 2120, "b", 520))
        admin_action(self.state, "restore", key, 2010)
        self.read(2010, disk(2010, status="Failing"), boot="b", uptime=410)
        self.assertEqual(self.incident()["shutdown_at"], 2130)

    def test_consumption_prevents_sequential_shutdowns_after_reboot(self):
        admin_action(self.state, "enable", None, 1000)
        self.read(1000, [disk(status="Failing"), disk(identity="device-b", name="sdb", status="Failing")])
        incident = eligible_shutdown(self.state, 1120, "a", 520)
        self.assertIsNotNone(incident)
        consume_shutdown(self.state, incident, 1120)
        self.state = json.loads(json.dumps(self.state))
        self.read(2000, [disk(2000, status="Failing"), disk(2000, identity="device-b", name="sdb", status="Failing")],
                  boot="b")
        self.assertIsNone(eligible_shutdown(self.state, 2200, "b", 600))
        self.assertEqual({row["shutdown_state"] for row in self.state["incidents"].values()},
                         {"dispatching", "covered"})
        self.read(2001, disk(2001, status="Failing", nvme_critical=4), boot="b")
        self.assertEqual(eligible_shutdown(self.state, 2200, "b", 600)["condition"], "nvme_media")

    def test_replacement_never_inherits_acknowledgement(self):
        admin_action(self.state, "enable", None, 1000)
        self.read(1000, disk(status="Failing"), present_names={"sda"})
        admin_action(self.state, "acknowledge", self.incident()["id"], 1000)
        replacement = disk(1001, identity="replacement", status="Failing")
        self.read(1001, replacement, present_names={"sda"})
        self.read(1121, {**replacement, "sampled_at": 1121}, uptime=520, present_names={"sda"})
        self.assertFalse(self.state["devices"]["device-a"]["present"])
        self.assertEqual(self.state["devices"]["device-a"]["risk"], "medium")
        candidate = eligible_shutdown(self.state, 1121, "a", 520)
        self.assertEqual(candidate["device_id"], "replacement")
        self.assertFalse(candidate["acknowledged"])

    def test_scan_failure_alone_does_not_report_disappearance(self):
        self.read(1000, disk())
        self.read(1200, [])
        self.read(1400, [])
        self.assertFalse(self.state["incidents"])


if __name__ == "__main__":
    unittest.main()
