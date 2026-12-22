"""Port selection fixtures for stopped containers, conflicts and concurrent installs."""

from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import socket
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "apps"))
import app_ports as ports


class PortTests(unittest.TestCase):
    def test_reuses_port_after_active_close_but_rejects_a_competing_listener(self):
        with socket.socket() as first:
            first.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            first.bind(("127.0.0.1", 0))
            port = first.getsockname()[1]
            first.listen()
            self.assertFalse(ports.available(port))
            with socket.create_connection(("127.0.0.1", port), timeout=2) as caller:
                peer, _ = first.accept()
                with peer:
                    peer.settimeout(2)
                    peer.shutdown(socket.SHUT_WR)
                    self.assertEqual(caller.recv(1), b"")
                    caller.shutdown(socket.SHUT_WR)
                    self.assertEqual(peer.recv(1), b"")

        # The serving side closed first, so its connection can still be in TCP TIME_WAIT.
        self.assertTrue(ports.available(port))
        with socket.socket() as restarted:
            restarted.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            restarted.bind(("127.0.0.1", port))
            restarted.listen()
            self.assertFalse(ports.available(port))

    def test_listener_inventory_includes_ipv4_and_ipv6(self):
        with tempfile.TemporaryDirectory() as scratch:
            proc = Path(scratch)
            (proc / "tcp").write_text("header\n  0: 0100007F:08EB 00000000:0000 0A\n"
                                     "  1: 0100007F:08EC 0100007F:0016 01\n")
            (proc / "tcp6").write_text("header\n  0: 00000000000000000000000000000000:08ED 0:0000 0A\n")
            with patch.object(ports, "Path", return_value=proc):
                self.assertEqual(ports.listeners(), {2283, 2285})

    def test_preferred_port_and_fallback_consider_all_observed_users(self):
        with (patch.object(ports, "listeners", return_value=set()),
              patch.object(ports, "container_ports", return_value=set()),
              patch.object(ports, "available", return_value=True)):
            self.assertEqual(ports.pick({}), 2283)
        with (patch.object(ports, "listeners", return_value={2283}),
              patch.object(ports, "container_ports", return_value={2284}),
              patch.object(ports, "available", side_effect=lambda port: port != 2286)):
            self.assertEqual(ports.pick({"a" * 32: 2285}), 2287)

    def test_stopped_container_persistent_bindings_are_reserved(self):
        existing = "a" * 64
        unrelated = "b" * 64
        rows = f'{existing} {{"2283/tcp":[{{"HostPort":"2283"}}]}}\n{unrelated} null'
        with patch.object(ports, "run", side_effect=[f"{existing}\n{unrelated}", rows]) as command:
            self.assertEqual(ports.container_ports(), {2283})
        self.assertIn("--all", command.call_args_list[0].args)
        with patch.object(ports, "run", side_effect=[f"{existing}\n{unrelated}", rows]):
            self.assertEqual(ports.container_ports(existing), set())

    def test_missing_container_binding_rows_fail_closed(self):
        identifier = "a" * 64
        with patch.object(ports, "run", side_effect=[identifier, ""]):
            with self.assertRaisesRegex(ports.Blocked, "inventory changed"):
                ports.container_ports()

    def test_concurrent_reservations_survive_recovery(self):
        with (tempfile.TemporaryDirectory() as scratch,
              patch.object(ports, "listeners", return_value=set()),
              patch.object(ports, "container_ports", return_value=set()),
              patch.object(ports, "available", return_value=True)):
            home = Path(scratch)
            identifiers = ["a" * 32, "b" * 32]
            with ThreadPoolExecutor(max_workers=2) as pool:
                assigned = list(pool.map(lambda job: ports.reserve(home, job), identifiers))
            self.assertEqual(sorted(assigned), [2283, 2284])
            self.assertEqual(ports.reserve(home, identifiers[0]), assigned[0])
            self.assertEqual(ports.preview(home), 2285)
            self.assertEqual(ports.reservations(ports.registry(home)), dict(zip(identifiers, assigned)))

    def test_revalidation_reports_port_conflicts(self):
        with (tempfile.TemporaryDirectory() as scratch,
              patch.object(ports, "listeners", return_value=set()) as bound,
              patch.object(ports, "container_ports", return_value=set()),
              patch.object(ports, "available", return_value=True)):
            home = Path(scratch)
            job = "a" * 32
            port = ports.reserve(home, job)
            ports.check(home, job, port)
            bound.return_value = {port}
            with self.assertRaisesRegex(ports.Blocked, "port is busy"):
                ports.check(home, job, port)
            with patch.object(ports, "run", side_effect=["true", f"127.0.0.1:{port}"]):
                ports.check(home, job, port, own_container="b" * 64)
            with patch.object(ports, "run", return_value="false"):
                with self.assertRaisesRegex(ports.Blocked, "port is busy"):
                    ports.check(home, job, port, own_container="b" * 64)


if __name__ == "__main__":
    unittest.main()
