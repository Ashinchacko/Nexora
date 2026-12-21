"""Exercise served certificates and Caddy reloads using only loopback traffic."""

import functools
import http.server
import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock


ROOT = Path(__file__).resolve().parents[2]
DEPLOY = ROOT / "deploy/certificates"
sys.path.insert(0, str(DEPLOY))
loader = importlib.machinery.SourceFileLoader("certificate_proxy_fixture", str(DEPLOY / "nexora-certificates"))
spec = importlib.util.spec_from_loader(loader.name, loader)
manager = importlib.util.module_from_spec(spec)
loader.exec_module(manager)


@unittest.skipUnless(os.environ.get("NEXORA_TEST_CADDY"), "provide a disposable Caddy binary")
class PrivateProxy(unittest.TestCase):
    def test_serves_the_ip_certificate_and_renews_at_the_same_url(self):
        caddy = os.environ["NEXORA_TEST_CADDY"]
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            (folder / "leaves").mkdir()
            (folder / "ca").mkdir()
            (folder / "index.html").write_text("fixture", encoding="ascii")
            handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=temp)
            with http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler) as upstream:
                thread = threading.Thread(target=upstream.serve_forever, daemon=True)
                thread.start()
                try:
                    self.verify_reload(folder, caddy, upstream.server_port)
                finally:
                    upstream.shutdown()
                    thread.join(5)

    def verify_reload(self, folder, caddy, upstream_port):
        admin = "unix/" + str(folder / "admin.sock")
        with socket.socket() as reservation, socket.socket() as other_reservation:
            reservation.bind(("127.0.0.1", 0))
            other_reservation.bind(("127.0.0.1", 0))
            port = reservation.getsockname()[1]
            other_port = other_reservation.getsockname()[1]
        config = {"address": "127.0.0.1"}
        (folder / "ca").rmdir()
        atomic = manager.atomic
        environment = os.environ | {"XDG_DATA_HOME": str(folder), "XDG_CONFIG_HOME": str(folder)}
        with (mock.patch.object(manager, "CONFIG", folder), mock.patch.object(manager, "STATE", folder),
              mock.patch.object(manager, "ADMIN", admin), mock.patch.object(manager, "PORTS", {port, other_port}),
              mock.patch.object(manager, "safe_root"), mock.patch.object(manager, "require",
                  wraps=lambda valid, message: None if valid or
                  message == "Application CA private key permissions are unsafe." else self.fail(message)),
              mock.patch.object(manager, "atomic", side_effect=lambda path, data, group=None: atomic(path, data))):
            manager.ensure_ca(folder / "ca")
            route = {"port": port, "host_port": upstream_port, "upstream_host": "127.0.0.1"}
            route["leaf"] = manager.make_leaf(config, "a" * 32, "b" * 32)
            other = route | {"port": other_port, "leaf": manager.make_leaf(config, "d" * 32, "e" * 32)}
            path = folder / "proxy.json"
            path.write_text(json.dumps(manager.proxy_config(config, {"first": route, "other": other})), encoding="ascii")
            subprocess.run([caddy, "validate", "--config", str(path)], check=True, env=environment, capture_output=True)
            proxy = subprocess.Popen([caddy, "run", "--config", str(path)], env=environment,
                                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                first = self.wait_for_certificate(config, route)["fingerprint"]
                self.assertNotEqual(first, self.wait_for_certificate(config, other)["fingerprint"])
                with self.assertRaises(ssl.SSLCertVerificationError):
                    with socket.create_connection(("127.0.0.1", port), timeout=3) as stream:
                        ssl.create_default_context().wrap_socket(stream, server_hostname="127.0.0.1").close()
                route["leaf"] = manager.make_leaf(config, "a" * 32, "c" * 32)
                path.write_text(json.dumps(manager.proxy_config(config, {"first": route})), encoding="ascii")
                subprocess.run([caddy, "reload", "--config", str(path), "--address", admin],
                               check=True, env=environment, capture_output=True)
                renewed = self.wait_for_certificate(config, route)["fingerprint"]
                self.assertNotEqual(first, renewed)
                with self.assertRaises(ConnectionRefusedError):
                    socket.create_connection(("127.0.0.1", other_port), timeout=3).close()
            finally:
                proxy.terminate()
                proxy.wait(timeout=10)

    def wait_for_certificate(self, config, route):
        deadline = time.monotonic() + 5
        while True:
            try:
                return manager.live_leaf(config, route, verify_http=True)
            except OSError:
                if time.monotonic() >= deadline:
                    raise
                time.sleep(.05)
