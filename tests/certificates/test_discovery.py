import json
import pathlib
import ssl
import sys
import unittest
from unittest.mock import MagicMock, patch


sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[2] / "deploy" / "certificates"))
import certificate_discovery as discovery


ADDRESS = "100.79.120.231"
POLICY = {"owner": "alice", "uid": 1001, "interface": "wt0", "address": ADDRESS}
CONTAINER = "a" * 64


def row(name, service, ports, *, container=CONTAINER, running=True):
    return [container, name, f"docker.io/example/{service}:stable", running, False, {
        "io.podman.compose.project": "nexora-immich", "com.docker.compose.service": service,
        "io.nexora.app": "immich",
    }, ports]


class DiscoveryTests(unittest.TestCase):
    def test_binding_requires_the_configured_interface_to_hold_its_exact_address(self):
        with patch.object(discovery, "bounded_command") as run:
            run.return_value = json.dumps([{"ifname": "wt0", "addr_info": [
                {"family": "inet", "local": ADDRESS}
            ]}]).encode()
            self.assertEqual(discovery.verify_netbird(POLICY), ADDRESS)
            run.assert_called_once_with(["/usr/bin/ip", "-j", "-4", "addr", "show", "dev", "wt0"], limit=32768)
            with self.assertRaises(discovery.DiscoveryError):
                discovery.verify_netbird(POLICY | {"address": "100.79.120.232"})
            run.reset_mock()
            with self.assertRaises(discovery.DiscoveryError):
                discovery.verify_netbird(POLICY | {"interface": "--help"})
            run.assert_not_called()

    def test_paths_are_selected_only_from_actual_running_local_web_candidates(self):
        settings = {"2283/tcp": [{"HostIp": "0.0.0.0", "HostPort": "12283"},
                                 {"HostIp": "10.10.10.4", "HostPort": "12284"},
                                 {"HostIp": ADDRESS, "HostPort": "12285"}],
                    "2283/udp": [{"HostIp": ADDRESS, "HostPort": "12286"}],
                    "22/tcp": [{"HostIp": ADDRESS, "HostPort": "2222"}]}
        rows = [row("immich-server", "immich-server", settings),
                row("immich-postgres", "postgresql", {"9999/tcp": [{"HostIp": "", "HostPort": "12345"}]}),
                row("immich-ml", "immich-machine-learning", settings),
                row("immich-old", "immich-web", settings, running=False)]
        items = list(discovery.candidates(rows, ADDRESS, 1001))
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["name"], "Immich")
        endpoints = list(items[0]["endpoints"].values())
        self.assertEqual([(item["host_port"], item["upstream_host"], item["exposed"]) for item in endpoints],
                         [(12283, "127.0.0.1", True), (12285, ADDRESS, True)])
        replacement = row("immich-server", "immich-server", settings, container="b" * 64)
        second = list(discovery.candidates([replacement], ADDRESS, 1001))[0]
        self.assertEqual(second["id"], items[0]["id"])
        self.assertEqual(set(second["endpoints"]), set(items[0]["endpoints"]))

    def test_hostname_mismatch_does_not_send_a_request_or_fall_back_to_cleartext(self):
        connection = MagicMock()
        context = MagicMock()
        failure = ssl.SSLCertVerificationError(1, "IP mismatch")
        failure.verify_code = 64
        context.wrap_socket.side_effect = failure
        with (patch.object(discovery.socket, "create_connection", return_value=connection) as connect,
              patch.object(discovery.ssl, "create_default_context", return_value=context),
              patch.object(discovery, "sends_http_headers") as request):
            result = discovery.probe({"upstream_host": "127.0.0.1", "host_port": 2283})
        connect.assert_called_once_with(("127.0.0.1", 2283), timeout=1.25)
        request.assert_not_called()
        self.assertEqual(result["status"], "hostname_mismatch")
        self.assertFalse(result["http_verified"])

    def test_probe_rejects_non_http_and_never_follows_redirect(self):
        connection = MagicMock()
        connection.recv.side_effect = [b"HTTP/1.1 30", b"2 Found\r\nLocation: http://example.test/private\r\n\r\n"]
        self.assertTrue(discovery.sends_http_headers(connection, "::1", 2283))
        connection.sendall.assert_called_once_with(b"HEAD / HTTP/1.1\r\nHost: [::1]:2283\r\nConnection: close\r\n\r\n")
        connection.recv.side_effect = [b"SSH-2.0-OpenSSH\r\n"]
        self.assertFalse(discovery.sends_http_headers(connection, "127.0.0.1", 2283))


if __name__ == "__main__":
    unittest.main()
