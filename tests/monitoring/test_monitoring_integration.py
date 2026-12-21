#!/usr/bin/env python3
"""Verify deployment wiring and collect real samples in a disposable database."""

import configparser
from contextlib import closing
import os
from pathlib import Path
import re
import shlex
import shutil
import signal
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest


ROOT = Path(__file__).resolve().parents[2]
UNIT = ROOT / "deploy/systemd/nexora-monitor.service"
TRACKED_UNITS = ("nexora.service", "nexora-firewall.service", "netbird")


def load_unit(path, *, strict=True):
    config = configparser.ConfigParser(interpolation=None, strict=strict)
    config.read_string(path.read_text(encoding="utf-8"))
    return config


def read_cpu_samples(database):
    if not database.is_file():
        return {}
    try:
        with closing(sqlite3.connect(f"{database.as_uri()}?mode=ro", uri=True, timeout=1)) as connection:
            return dict(connection.execute("""
                SELECT ts_ms, a FROM monitor_raw
                WHERE kind = 0 AND series = '' AND a IS NOT NULL
                ORDER BY ts_ms
                """))
    except sqlite3.OperationalError as error:
        if "no such table" in str(error) or "database is locked" in str(error):
            return {}
        raise


def wait_for_samples(process, database, minimum, after=0):
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        if process.poll() is not None:
            output = process.stderr.read()
            raise AssertionError(f"Collector exited ({process.returncode}): {output}")
        samples = read_cpu_samples(database)
        if sum(timestamp > after for timestamp in samples) >= minimum:
            return samples
        time.sleep(0.1)
    raise AssertionError(f"No new CPU samples before the deadline: {read_cpu_samples(database)}")


class MonitoringDeployment(unittest.TestCase):
    def test_monitoring_boot_and_privilege_boundary(self):
        unit = load_unit(UNIT)
        dependencies = " ".join(unit["Unit"].values()).lower()
        for dependency in (*TRACKED_UNITS, "network-online.target"):
            self.assertNotIn(dependency, dependencies)
        self.assertIn("multi-user.target", unit["Install"]["WantedBy"].split())
        service = unit["Service"]
        self.assertEqual(service["User"], "nexora")
        self.assertEqual(service["Group"], "nexora")
        self.assertTrue(service.getboolean("NoNewPrivileges"))
        self.assertEqual(service["CapabilityBoundingSet"], "")
        self.assertEqual(service["AmbientCapabilities"], "")
        self.assertEqual(service["StateDirectoryMode"], "0700")
        self.assertEqual(service["UMask"], "0077")
        self.assertIn(service["Restart"], ("on-failure", "always"))
        self.assertFalse(service.getboolean("PrivateNetwork", fallback=False),
                         "The collector needs the host network counters")
        self.assertEqual(service["SocketBindDeny"], "any")
        self.assertEqual(set(service["RestrictAddressFamilies"].split()), {"AF_NETLINK", "AF_UNIX"})

    def test_deployment_uses_separate_persistent_database(self):
        service = load_unit(UNIT)["Service"]
        server_service = load_unit(ROOT / "deploy/systemd/nexora.service", strict=False)["Service"]
        args = shlex.split(service["ExecStart"])
        self.assertIn("--mode=monitor", args)
        self.assertEqual(args[0], shlex.split(server_service["ExecStart"])[0])
        self.assertEqual(service["StateDirectory"], server_service["StateDirectory"])

        worker = (ROOT / "deploy/install-backend.sh").read_text(encoding="utf-8")
        installer = (ROOT / "install.sh").read_text(encoding="utf-8")
        self.assertRegex(installer, r'nexora(?:-monitor|\{[^}]*-monitor[^}]*\})\.service')
        self.assertRegex(worker, r'(?m)^\s*publish\s+.*nexora-monitor\.service')
        self.assertRegex(worker, r'(?m)^\s*systemctl enable(?: --now)? nexora-monitor\.service')
        self.assertNotRegex(worker, r'(?im)\b(?:rm|shred|truncate)\b[^\n]*monitoring\.sqlite')


@unittest.skipUnless(sys.platform.startswith("linux") and os.geteuid() != 0,
                     "requires a Linux user without root privileges")
class MonitoringProcess(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory(prefix="nexora-monitor-test-")
        cls.addClassCleanup(cls.directory.cleanup)
        prebuilt = os.environ.get("NEXORA_MONITOR_TEST_BINARY")
        if prebuilt:
            cls.binary = Path(prebuilt).resolve(strict=True)
            return
        go = os.environ.get("GO") or shutil.which("go")
        if not go:
            raise unittest.SkipTest("Go is required to build the collector")
        cls.binary = Path(cls.directory.name) / "nexora-server"
        subprocess.run(
            [go, "build", "-mod=readonly", "-o", str(cls.binary), "./cmd/nexora"],
            cwd=ROOT / "server",
            check=True,
            timeout=240,
        )

    def launch(self, database, prefix=(), *, use_default_path=False):
        database_option = (
            f"--db={database.parent / 'auth.sqlite'}"
            if use_default_path
            else f"--history-db={database}"
        )
        process = subprocess.Popen(
            [*prefix, str(self.binary), "--mode=monitor", database_option],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            text=True,
            env={**os.environ, "GOMAXPROCS": "2"},
        )
        self.addCleanup(self.stop, process)
        return process

    @staticmethod
    def stop(process):
        if process.poll() is None:
            process.terminate()
        try:
            process.communicate(timeout=8)
        except subprocess.TimeoutExpired:
            process.kill()
            process.communicate(timeout=5)
            raise

    def test_unprivileged_collector_survives_restart(self):
        database = Path(self.directory.name) / "restart.sqlite"
        before = self.launch(database)
        earlier = wait_for_samples(before, database, minimum=3)
        status = Path(f"/proc/{before.pid}/status").read_text(encoding="utf-8")
        self.assertRegex(status, rf"(?m)^Uid:\s+{os.geteuid()}\s+{os.geteuid()}\s")
        self.assertEqual(database.stat().st_mode & 0o777, 0o600)
        before.kill()
        before.communicate(timeout=8)
        self.assertEqual(before.returncode, -signal.SIGKILL)

        after = self.launch(database)
        later = wait_for_samples(after, database, minimum=3, after=max(earlier))
        self.assertEqual({timestamp: later[timestamp] for timestamp in earlier}, earlier)
        self.assertTrue(all(0 <= value <= 100 for value in later.values()))
        self.stop(after)
        self.assertEqual(after.returncode, 0)

    def test_collector_runs_without_network_or_api_process(self):
        unshare = shutil.which("unshare")
        if not unshare:
            self.skipTest("unshare is needed for the isolated network")
        isolated = (unshare, "--map-current-user", "--net", "--")
        check = subprocess.run(
            [*isolated, "cat", "/proc/net/dev"],
            capture_output=True,
            text=True,
            timeout=5,
        )
        if check.returncode:
            self.skipTest(f"Network namespace unavailable: {check.stderr.strip()}")
        self.assertEqual(re.findall(r"(?m)^\s*(\S+):", check.stdout), ["lo"])

        database = Path(self.directory.name) / "monitoring.sqlite"
        process = self.launch(database, isolated, use_default_path=True)
        samples = wait_for_samples(process, database, minimum=3)
        self.assertGreater(max(samples) - min(samples), 1_000)
        self.assertFalse((database.parent / "auth.sqlite").exists())
        self.stop(process)
        self.assertEqual(process.returncode, 0)


if __name__ == "__main__":
    unittest.main()
