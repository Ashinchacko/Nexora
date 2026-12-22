"""Host boundary tests. No test opens a physical drive or requests real shutdown."""
import contextlib
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

MODULE = Path(__file__).resolve().parents[2] / "deploy" / "drive-protection" / "drive-protection.py"
spec = importlib.util.spec_from_file_location("drive_protection_host", MODULE)
host = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = host
spec.loader.exec_module(host)


class HostBoundary(unittest.TestCase):
    def test_monitor_persists_a_countdown_without_a_phone_or_dispatching(self):
        state = host.initial_state()
        state["enabled"] = True
        sample = {"identity": "a" * 32, "name": "sda", "model": "Fixture", "status": "Failing", "sampled_at": 900}
        with (patch.object(host.os, "geteuid", return_value=0),
              patch.object(host, "locked_state", return_value=contextlib.nullcontext((state, 2))),
              patch.object(host, "timebase", return_value=(900, "boot", 800)),
              patch.object(host, "observations", return_value=([sample], {"sda"}, [])),
              patch.object(host, "save") as save, patch.object(host, "dispatch") as dispatch):
            host.main(["monitor"])
        incident = next(iter(state["incidents"].values()))
        self.assertEqual(incident["shutdown_at"], 1020)
        self.assertEqual(incident["shutdown_state"], "pending")
        save.assert_called_once_with(state, 2)
        dispatch.assert_not_called()

    def test_flag_is_explicit_and_attempt_is_recorded_before_dispatch(self):
        state = host.initial_state()
        state["enabled"] = True
        sample = {"identity": "a" * 32, "name": "sda", "model": "Fixture", "status": "Failing", "sampled_at": 900}
        host.evaluate(state, [sample], 900, "boot", 800, present_names={"sda"})
        events = []
        def saved(state, group):
            incident = next(iter(state["incidents"].values()))
            self.assertTrue(incident["shutdown_history"])
            events.append("persisted")
        def command(*args):
            events.append(args)
            self.assertEqual(args, ("/usr/bin/systemctl", "--no-ask-password", "--check-inhibitors=yes", "poweroff"))
        with (patch.object(host, "hold_maintenance_locks", return_value=contextlib.nullcontext()),
              patch.object(host, "blocking_reason", return_value=None),
              patch.object(host, "command", side_effect=command),
              patch.object(host, "save", side_effect=saved)):
            host.dispatch(state, 2, 1020, "boot", 920)
            host.dispatch(state, 2, 1021, "boot", 921)
        self.assertEqual(len(events), 2)
        self.assertEqual(events[0], "persisted")
        self.assertEqual(next(iter(state["incidents"].values()))["shutdown_state"], "requested")

    def test_active_inhibitor_defers_without_consuming_the_incident(self):
        state = host.initial_state()
        state["enabled"] = True
        sample = {"identity": "a" * 32, "name": "sda", "model": "Fixture", "status": "Failing", "sampled_at": 900}
        host.evaluate(state, [sample], 900, "boot", 800, present_names={"sda"})
        with (patch.object(host, "hold_maintenance_locks", return_value=contextlib.nullcontext()),
              patch.object(host, "blocking_reason", return_value="A shutdown inhibitor is active."),
              patch.object(host, "command") as run, patch.object(host, "save") as save):
            host.dispatch(state, 2, 1020, "boot", 920)
        incident = next(iter(state["incidents"].values()))
        self.assertEqual(incident["shutdown_state"], "deferred")
        self.assertEqual(incident["shutdown_history"], [])
        run.assert_not_called()
        save.assert_not_called()

    def test_btrfs_statistics_are_bound_to_mounted_physical_members(self):
        doc = {"__header": {"version": "1"}, "device-stats": [
            {"device": "/dev/sda", "devid": 1, "read_io_errs": 3, "write_io_errs": 0, "corruption_errs": -1},
            {"device": "/dev/sdz", "devid": 2, "read_io_errs": 10},
        ]}
        self.assertEqual(host.btrfs_counters(doc, {"sda"}), {1: ("sda", {"read_io_errs": 3, "write_io_errs": 0})})

    def test_logind_output_requires_verifiable_block_state(self):
        with patch.object(host, "command", side_effect=["b false", 's "sleep:shutdown"']):
            self.assertIn("inhibitor", host.blocking_reason())
        with patch.object(host, "command", side_effect=["b unexpected"]):
            self.assertIn("unknown", host.blocking_reason())


if __name__ == "__main__":
    unittest.main()
