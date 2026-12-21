"""No real provider, service, network, block device or host configuration calls."""
from contextlib import nullcontext
import gzip
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "deploy/apps"))
import app_backup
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
        self.config = worker.options(dict(media="a" * 64, database="a" * 64, backup="a" * 64,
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
            self.assertEqual(len(set(paths.values())), 3)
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

    def test_capacity_aggregated_and_shared_physical_disks_warn(self):
        other = self.root | dict(id="b" * 64, _members={"disk1", "disk2"}, _uuid="other")
        checks = []
        worker.storage_checks(checks, self.config | dict(backup=other["id"]),
                              [self.root | dict(availableBytes=3 * 1024**3), other])
        self.assertTrue(any(c["required"] and not c["ok"] for c in checks))
        self.assertTrue(any(c["name"] == "Backup separation" and not c["ok"] for c in checks))


class AdmissionTest(Fixture):
    def test_strict_options(self):
        for item in (dict(command="shell"), dict(media="../../etc"), dict(ml=1), dict(port=True),
                     dict(port=1023), dict(timezone="../UTC"), dict(backupFrequency="*"),
                     dict(retention=0), dict(monthlyRetention=25), dict(weeklyRetention=53)):
            with self.assertRaises(Blocked):
                worker.options(self.config | item)
        self.assertEqual(worker.options(self.config | dict(backupEnabled=False, backup=""))["backup"], "")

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
            self.assertEqual(self.worker.load()["state"], "queued")
            self.assertEqual(args[-1], self.worker.load()["jobId"])
            calls.append(args)
        self.stub(worker, "run", side_effect=dispatch)
        response = self.worker.request(dict(action="install", drive=self.root["id"]))
        self.assertEqual(response["state"], "queued")
        self.assertEqual(response["config"]["port"], 2284)
        self.assertFalse(self.worker.load()["config"]["backupEnabled"])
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
    def test_scheduled_units_only_call_the_fixed_worker(self):
        units = runtime.unit_files(self.config)
        self.assertIn("03:30:00 Etc/UTC", units[runtime.TIMER])
        self.assertIn("Persistent=true", units[runtime.TIMER])
        self.assertIn("ExecStart=/usr/local/bin/nexora-apps autostart", units[runtime.SERVICE])
        self.assertNotIn(runtime.TIMER, runtime.unit_files(self.config | dict(backupEnabled=False)))
        self.assertIn("Sun ", runtime.unit_files(self.config | dict(backupFrequency="weekly"))[runtime.TIMER])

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
        run.side_effect = [states, "0.0.0.0:2283", "running unhealthy", states, "127.0.0.1:2283"]
        self.assertFalse(runtime.healthy(self.job, self.ids))
        self.assertFalse(runtime.healthy(self.job, self.ids))
        self.assertTrue(runtime.healthy(self.job, self.ids))
        ping.assert_called_once()


class BackupTest(Fixture):
    def test_failed_dump_keeps_previous_archives(self):
        existing = self.home / "older.sql.gz"
        existing.write_bytes(b"retain")
        self.stub(app_backup.subprocess, "run", side_effect=subprocess.CalledProcessError(1, "pg_dump"))
        with self.assertRaises(Blocked):
            app_backup.dump(self.home, self.job, "c" * 64)
        self.assertEqual(existing.read_bytes(), b"retain")
        self.assertEqual(list(self.home.glob(".dump-*")), [])

    def test_success_publishes_owner_only_and_prunes_only_our_files(self):
        def fake_dump(command, **kw):
            self.assertIn("pg_dump", command)
            self.assertIn("--no-password", command)
            kw["stdout"].write(b"fixture SQL")
        self.stub(app_backup.subprocess, "run", side_effect=fake_dump)
        self.config.update(retention=1, weeklyRetention=0, monthlyRetention=0)
        old = self.home / f"immich-{self.job['jobId']}-20200101T030000000000Z.sql.gz"
        old.touch(mode=0o600)
        unrelated = self.home / "unrelated.sql.gz"
        unrelated.touch()
        app_backup.dump(self.home, self.job, "c" * 64)
        self.assertTrue(unrelated.exists())
        self.assertFalse(old.exists())
        archive, = self.home.glob("immich-*.sql.gz")
        self.assertEqual(stat.S_IMODE(archive.stat().st_mode), 0o600)
        self.assertEqual(gzip.decompress(archive.read_bytes()), b"fixture SQL")


if __name__ == "__main__":
    unittest.main()
