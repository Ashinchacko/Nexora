"""Run certificate manager fixtures without changing a server or proxy."""

import importlib.machinery
import importlib.util
import os
from pathlib import Path
import ssl
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "deploy/certificates"))
loader = importlib.machinery.SourceFileLoader("certificate_manager", str(ROOT / "deploy/certificates/nexora-certificates"))
manager = importlib.util.module_from_spec(importlib.util.spec_from_loader(loader.name, loader))
loader.exec_module(manager)

POLICY = {"address": "100.64.12.8"}
FIRST = "a" * 32
SECOND = "b" * 32


def route(port, endpoint):
    return {"port": port, "leaf": endpoint + "-" + FIRST, "host_port": 2283, "upstream_host": "127.0.0.1"}


class CertificateManagerTests(unittest.TestCase):
    def test_proxy_binds_only_private_addresses_and_selects_distinct_leaves(self):
        config = manager.proxy_config(POLICY, {FIRST: route(18443, FIRST), SECOND: route(18444, SECOND)})
        self.assertEqual(config["admin"]["listen"], manager.ADMIN)
        servers = config["apps"]["http"]["servers"]
        self.assertEqual(servers["app-18443"]["listen"], ["100.64.12.8:18443"])
        self.assertEqual(servers["app-18444"]["listen"], ["100.64.12.8:18444"])
        for index, tag in enumerate((FIRST + "-" + FIRST, SECOND + "-" + FIRST)):
            server = servers[f"app-{18443 + index}"]
            self.assertEqual(server["tls_connection_policies"][0]["certificate_selection"], {"any_tag": [tag]})
            self.assertEqual(config["apps"]["tls"]["certificates"]["load_files"][index]["tags"], [tag])

    def test_proxy_refuses_nonlocal_and_backend_upstreams(self):
        for host, port in (("127.0.0.1", 8443), ("192.168.1.7", 2283), ("127.0.0.1", 18444)):
            with self.subTest(host=host, port=port), self.assertRaises(manager.Rejected):
                manager.proxy_config(POLICY, {FIRST: route(18443, FIRST) | {"upstream_host": host, "host_port": port}})

    def test_changed_endpoint_cannot_reuse_a_saved_https_route(self):
        published = route(18443, FIRST) | {"app_id": "photos", "binding": "127.0.0.1", "container_port": 8080}
        item = published | {"id": FIRST, "scheme": "http", "http_verified": True}
        self.assertEqual(manager.active_routes({FIRST: published}, [{"id": "photos", "endpoints": [item]}]),
                         {FIRST: published})
        for changed in (item | {"id": SECOND}, item | {"binding": "0.0.0.0"}, item | {"http_verified": False}):
            self.assertEqual(manager.active_routes({FIRST: published}, [{"id": "photos", "endpoints": [changed]}]), {})

    def test_failed_proxy_reload_restores_previous_configuration(self):
        with tempfile.TemporaryDirectory() as scratch, patch.object(manager, "CONFIG", Path(scratch)), \
                patch.object(manager, "STATE", Path(scratch)), patch.object(manager, "save") as save, \
                patch.object(manager, "command", side_effect=[b"", b"", b""]), \
                patch.object(manager, "live_leaf", side_effect=manager.Rejected("TLS verification failed")):
            previous = {FIRST: route(18443, FIRST)}
            proposed = {SECOND: route(18444, SECOND)}
            with patch.object(manager, "read", return_value=manager.proxy_config(POLICY, previous)), \
                    self.assertRaisesRegex(manager.Rejected, "TLS verification"):
                manager.deploy(POLICY, proposed, proposed.values(), proposed=proposed)
            self.assertEqual(save.call_args.args[1], manager.proxy_config(POLICY, previous))

    @unittest.skipUnless(Path("/usr/bin/openssl").exists(), "OpenSSL is required")
    def test_ca_persists_and_leaf_has_only_the_private_ip_san(self):
        with tempfile.TemporaryDirectory() as scratch, patch.object(manager, "CONFIG", Path(scratch)), \
                patch.object(manager, "STATE", Path(scratch)), patch.object(manager, "safe_root"), \
                patch.object(manager.grp, "getgrnam") as group, patch.object(os, "fchown"), \
                patch.object(manager, "require", wraps=lambda valid, message: (
                    None if valid or message == "Application CA private key permissions are unsafe."
                    else self.fail(message))):
            group.return_value.gr_gid = 0
            (Path(scratch) / "leaves").mkdir()
            manager.initialize(POLICY)
            root_before = manager.ca_path().read_bytes()
            manager.initialize(POLICY)
            self.assertEqual(root_before, manager.ca_path().read_bytes())
            leaf = manager.make_leaf(POLICY, FIRST, SECOND)
            cert = Path(scratch) / "leaves" / (leaf + ".pem")
            metadata = manager.inspect_certificate(ssl.PEM_cert_to_DER_cert(cert.read_text()))
            self.assertEqual(metadata["sans"], ["IP Address:100.64.12.8"])
            manager.command("/usr/bin/openssl", "verify", "-x509_strict", "-purpose", "sslserver",
                            "-CAfile", str(manager.ca_path()), "-verify_ip", POLICY["address"], str(cert))
            with self.assertRaises(manager.subprocess.CalledProcessError):
                manager.command("/usr/bin/openssl", "verify", "-CAfile", str(manager.ca_path()),
                                "-verify_ip", "100.64.12.9", str(cert))
            with patch.object(manager, "PUBLIC", Path(scratch) / "status.json"):
                job = {"id": FIRST, "action": "rotate", "endpoint_id": ""}
                manager.change(POLICY, job, [])
                rotated = manager.ca_path().read_bytes()
                self.assertNotEqual(root_before, rotated)
                manager.change(POLICY, job, [])
                self.assertEqual(rotated, manager.ca_path().read_bytes())


if __name__ == "__main__":
    unittest.main()
