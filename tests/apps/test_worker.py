"""No real provider, service, network, block device or host configuration calls."""
from contextlib import nullcontext
import json
import os
from pathlib import Path
import stat
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "deploy/apps"))
from app_common import Blocked, lock, save
import app_runtime as runtime
import app_storage as storage
import immich
import worker


class Fixture(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name)
        self.worker = worker.Worker(self.home, {"owner": "test"})
        fd = os.open(self.home, os.O_DIRECTORY)
        self.addCleanup(os.close, fd)
        self.root = dict(id="a" * 64, path=str(self.home), availableBytes=8 * 1024**3,
                         filesystem="ext4", _mount=storage.mounted_id(fd), _members={"disk1"},
                         _ssd=True, _uuid="fixture")
        self.config = worker.options(dict(media="a" * 64, database="a" * 64,
                                          timezone="Etc/UTC", ml=True))
        self.job = dict(jobId="a1" * 16, action="install", version=immich.VERSION,
                        config=self.config, registered=False, state="queued", stage="queued")
        self.ids = {name: str(index) * 64 for index, name in enumerate(immich.CONTAINERS.values())}
        self.stub(self.worker, "roots", return_value=[self.root])

    def stub(self, target, name, **kw):
        cm = patch.object(target, name, **kw)
        self.addCleanup(cm.stop)
        return cm.start()


class StorageTest(Fixture):
    def test_preflight_does_not_create_folders_then_requires_exclusive_marker(self):
        with storage.locations(self.config, [self.root]) as paths:
            self.assertFalse(any(p.exists() for p in paths.values()))
        with storage.locations(self.config, [self.root], self.job["jobId"], create=True) as paths:
            self.assertEqual(set(paths), {"media", "database"})
            self.assertTrue(all(p.is_dir() for p in paths.values()))
        for job in (None, "c" * 32):
            with self.assertRaises(Blocked), storage.locations(self.config, [self.root], job):
                pass

    def test_changed_mount_symlink_hidden_folder_and_escape_fail_closed(self):
        (self.home / "link").symlink_to(self.home)
        for child in ("link", ".ssh", "../unsafe"):
            config = self.config | dict(mediaPath=f"{self.home}/{child}")
            with self.assertRaises((Blocked, OSError)), storage.locations(config, [self.root]):
                pass
        for change in (dict(_mount=0), dict(id="b" * 64)):
            with self.assertRaises(Blocked), storage.locations(self.config, [self.root | change]):
                pass
        self.assertFalse((self.home / "nexora-immich").exists())

    def test_removed_data_folder_is_not_recreated_on_retry(self):
        with self.worker.guarded(self.job, create=True) as paths:
            paths["database"].rename(paths["database"].with_name("existing"))
        with self.assertRaises(FileNotFoundError), self.worker.guarded(self.job):
            pass
        self.assertFalse(paths["database"].exists())
        paths["database"].mkdir()
        with self.assertRaises(Blocked), self.worker.guarded(self.job):
            pass

    def test_btrfs_identity_requires_uuid_and_subvolume(self):
        row = dict(id=self.root["_mount"], target="/", uuid="e6d49bae-6ea8-4063-ae14-80d65a8039d0",
                   options="rw,subvolid=258", fstype="btrfs", fsroot="/main")
        first = storage.candidate(self.home, row, {})
        self.assertNotEqual(first["id"], storage.candidate(self.home, row | dict(fsroot="/other"), {})["id"])
        for attrs in (dict(options="rw"), dict(options="rw,degraded,subvolid=258"),
                      dict(fstype="nfs"), dict(uuid=""), dict(fstype="ntfs"), dict(fstype="exfat")):
            self.assertIsNone(storage.candidate(self.home, row | attrs, {}))

    def test_labels_and_only_matching_btrfs_profiles(self):
        base = self.home / "fixture/allocation"
        for category in ("data", "metadata"):
            (base / category / "raid1").mkdir(parents=True)
            (base / category / "bytes_used").touch()
        self.assertEqual(storage.btrfs_level("fixture", self.home), "Btrfs RAID 1")
        (base / "data/single").mkdir()
        self.assertEqual(storage.btrfs_level("fixture", self.home), "")
        self.assertEqual(storage.btrfs_level("missing", self.home), "")
        row = dict(id=self.root["_mount"], target="/", uuid="e6d49bae-6ea8-4063-ae14-80d65a8039d0",
                   options="rw", fstype="ext4", fsroot="/", label="General_Storage")
        self.assertEqual(storage.candidate(self.home, row, {})["name"], "General_Storage")

    def test_capacity_aggregates_media_and_database(self):
        checks = []
        worker.storage_checks(checks, self.config, [self.root | dict(availableBytes=3 * 1024**3)])
        self.assertTrue(any(c["required"] and not c["ok"] for c in checks))


class AdmissionTest(Fixture):
    def test_strict_options(self):
        for item in (dict(command="shell"), dict(media="../../etc"), dict(ml=1), dict(port=True),
                     dict(port=1023), dict(timezone="../UTC"), dict(backupFrequency="*"),
                     dict(retention=0), dict(monthlyRetention=25), dict(weeklyRetention=53)):
            with self.assertRaises(Blocked):
                worker.options(self.config | item)

    def test_nonblocking_lock_and_private_atomic_history(self):
        path = self.home / "lock"
        with lock(path), self.assertRaises(Blocked), lock(path):
            pass
        for n in range(28):
            self.worker.record(self.job, "running", "pull", f"Stage {n}")
        self.assertEqual(len(self.worker.load()["logs"]), 24)
        self.assertEqual(stat.S_IMODE(self.worker.job_file.stat().st_mode), 0o600)

    def test_admission_is_durable_before_systemd_and_deduplicates(self):
        self.stub(self.worker, "checks", return_value=([], True))
        self.stub(worker.app_ports, "preview", return_value=2283)
        self.stub(worker.app_ports, "reserve", return_value=2284)
        calls = []

        def dispatch(*args):
            job = self.worker.load()
            self.assertEqual(job["state"], "queued")
            self.assertIn("--unit=" + job["unit"], args)
            self.assertEqual(args[-3:], ("work", job["jobId"], job["operationId"]))
            calls.append(args)
        self.stub(worker, "run", side_effect=dispatch)
        response = self.worker.request(dict(action="install", drive=self.root["id"]))
        self.assertEqual(response["state"], "queued")
        self.assertEqual(response["config"]["port"], 2284)
        self.assertNotIn("backupEnabled", self.worker.load()["config"])
        self.assertNotIn("files", response)
        with self.assertRaises(Blocked):
            self.worker.request(dict(action="install", drive=self.root["id"]))
        with self.assertRaises(Blocked):
            self.worker.request(dict(action="retry", jobId="b" * 32))
        self.assertEqual(len(calls), 1)
        self.assertEqual(calls[0][0], "/usr/bin/systemd-run")
        self.assertIn("--user", calls[0])

    def test_unmanaged_stack_never_accepted(self):
        row = dict(Names=["immich_server"], Id="b" * 64, Labels={})
        self.stub(runtime, "run", return_value=json.dumps([row]))
        with self.assertRaises(Blocked):
            runtime.containers()
        with self.assertRaises(Blocked):
            runtime.containers(self.job["jobId"])

    def test_recovery_never_replays_interrupted_work(self):
        self.job.update(updatedAt=1)
        self.stub(worker, "run", return_value="inactive")
        response = self.worker.status(self.job)
        self.assertEqual(response["state"], "failed")
        self.assertEqual(response["url"], "")

    def test_status_checks_the_persisted_operation_unit(self):
        operation = "a" * 32
        unit = runtime.operation_unit(operation)
        self.job.update(updatedAt=1, operationId=operation, unit=unit)
        run = self.stub(worker, "run", return_value="active")
        self.assertEqual(self.worker.status(self.job)["state"], "queued")
        run.assert_called_once_with(*runtime.SYSTEMCTL, "show", "--property=ActiveState", "--value", unit)

    def test_changed_identity_hides_open(self):
        self.job.update(state="ready", ids=self.ids, registered=True)
        self.stub(runtime, "containers", return_value={})
        ping = self.stub(runtime, "access")
        self.assertEqual(self.worker.status(self.job)["state"], "failed")
        ping.assert_not_called()

    def test_no_provider_output_persisted_on_error(self):
        self.stub(worker, "lock", return_value=nullcontext())
        self.stub(worker, "maintenance")
        self.stub(self.worker, "deploy", side_effect=ValueError("DB_PASSWORD=secret"))
        save(self.worker.job_file, self.job)
        with self.assertRaises(ValueError):
            self.worker.execute(["work", self.job["jobId"]])
        saved = self.worker.load()
        self.assertEqual(saved["state"], "failed")
        self.assertNotIn("secret", self.worker.job_file.read_text())


class HostTest(Fixture):
    def test_only_guarded_startup_is_generated(self):
        units = runtime.unit_files()
        self.assertEqual(set(units), {runtime.SERVICE})
        self.assertIn("ExecStart=/usr/local/bin/nexora-apps autostart", units[runtime.SERVICE])

    def test_open_requires_attestation_overlay_dns_and_live_https_ping(self):
        policy = dict(url="https://photos.example:9443", netbird_ip="100.90.80.11", first_run_restricted=True)
        dns = self.stub(runtime.socket, "getaddrinfo", return_value=[(0, 0, 0, "", ("100.90.80.11", 9443))])
        ping = self.stub(runtime, "ping", return_value=True)
        self.assertEqual(runtime.access(policy), policy["url"])
        for attrs in (dict(first_run_restricted=False), dict(url="http://photos.example"),
                      dict(url="https://foo@photos.example"), dict(url="https://photos.example/path"),
                      dict(netbird_ip="127.0.0.1")):
            self.assertFalse(runtime.access(policy | attrs))
        self.assertEqual(ping.call_count, 1)
        dns.return_value.append((0, 0, 0, "", ("192.0.2.1", 9443)))
        self.assertFalse(runtime.access(policy))

    def test_ping_rejects_redirects_and_wrong_payloads(self):
        for status, body, result in ((200, b'{"res":"pong"}', True), (302, b'{"res":"pong"}', False),
                                     (200, b"not json", False), (200, b'{"res":"ok"}', False)):
            conn = Mock()
            conn.getresponse.return_value.status = status
            conn.getresponse.return_value.read.return_value = body
            self.assertEqual(runtime.ping(conn), result)

    def test_health_checks_every_container_and_loopback(self):
        run = self.stub(runtime, "run")
        ping = self.stub(runtime, "ping", return_value=True)
        states = "\n".join(self.ids.values())
        healthy = "\n".join("healthy" for _ in self.ids)
        run.side_effect = [states, healthy, "0.0.0.0:2283", "not running",
                           states, healthy, "127.0.0.1:2283"]
        self.assertFalse(runtime.healthy(self.job, self.ids))
        self.assertFalse(runtime.healthy(self.job, self.ids))
        self.assertTrue(runtime.healthy(self.job, self.ids))
        ping.assert_called_once()

    def test_missing_image_healthcheck_requires_direct_probe(self):
        run = self.stub(runtime, "run")
        ready = self.stub(runtime, "dependency_ready", return_value=False)
        self.stub(runtime, "ping", return_value=True)
        states = "\n".join(self.ids.values())
        database = runtime.immich.CONTAINERS["database"]
        probes = "\n".join("none" if name == database else "healthy" for name in self.ids)
        run.side_effect = [states, probes, states, probes, "127.0.0.1:2283"]
        self.assertFalse(runtime.healthy(self.job, self.ids))
        ready.return_value = True
        self.assertTrue(runtime.healthy(self.job, self.ids))
        ready.assert_called_with("database", self.ids[database])

    def test_starts_frontend_only_after_database_and_cache_answer(self):
        compose = self.stub(runtime, "compose")
        self.stub(runtime, "containers", return_value=self.ids)
        self.stub(runtime, "run", return_value="running")
        self.stub(runtime.time, "sleep")
        database_polls = []
        def ready(service, identifier):
            if service == "database":
                database_polls.append(identifier)
                self.assertEqual(compose.call_count, 1)
                return len(database_polls) == 2
            return True
        self.stub(runtime, "dependency_ready", side_effect=ready)
        runtime.start_stack(self.home, self.job)
        self.assertEqual([call.args[1:] for call in compose.call_args_list],
                         [("up", "-d", "--no-recreate", "database", "redis"),
                          ("up", "-d", "--no-recreate")])



if __name__ == "__main__":
    unittest.main()
