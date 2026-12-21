"""Single-drive Immich path and official Compose regression tests."""

import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "deploy" / "apps"))
import app_storage
from app_common import Blocked
import immich


class SingleDriveTests(unittest.TestCase):
    def setUp(self):
        self.workspace = tempfile.TemporaryDirectory()
        self.addCleanup(self.workspace.cleanup)
        self.mount = Path(self.workspace.name).resolve()
        patcher = patch.object(app_storage, "mounted_id", return_value=700)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.root = {"id": "selected", "path": str(self.mount), "_mount": 700}
        self.config = {"layout": 2, "media": "selected", "database": "selected", "backupEnabled": False}

    def test_preflight_does_not_write_then_job_claims_one_private_subtree(self):
        with app_storage.locations(self.config, [self.root]) as paths:
            self.assertFalse(paths["config"].parent.parent.exists())
        with app_storage.locations(self.config, [self.root], "1" * 32, create=True) as paths:
            project = self.mount / "Applications" / "Immich"
            self.assertEqual(paths, {"config": project / "config", "media": project / "library",
                                     "database": project / "database", "model_cache": project / "model-cache"})
            self.assertTrue(all(os.stat(path).st_mode & 0o777 == 0o700 for path in paths.values()))
            (paths["database"] / "existing").write_text("Keep existing data.")
        with app_storage.locations(self.config, [self.root], "1" * 32) as paths:
            self.assertEqual((paths["database"] / "existing").read_text(), "Keep existing data.")
        with self.assertRaisesRegex(Blocked, "another Immich installation"):
            with app_storage.locations(self.config, [self.root], "2" * 32, create=True):
                pass

    def test_rejects_unavailable_or_cross_drive_selection_and_symlink(self):
        with self.assertRaisesRegex(Blocked, "missing or its identity changed"):
            with app_storage.locations(self.config, []):
                pass
        with self.assertRaisesRegex(Blocked, "one installation drive"):
            with app_storage.locations({**self.config, "database": "other"}, [self.root]):
                pass
        (self.mount / "Applications").symlink_to(self.mount, target_is_directory=True)
        with self.assertRaises(OSError):
            with app_storage.locations(self.config, [self.root], "1" * 32, create=True):
                pass

    def test_managed_writable_data_directory_must_remain_on_selected_mount(self):
        data = self.mount / "data"
        data.mkdir(mode=0o700)
        original = os.fstat

        def stat_root_as_root(fd):
            metadata = original(fd)
            if metadata.st_ino == self.mount.stat().st_ino:
                fields = list(metadata)
                fields[4] = 0
                return os.stat_result(fields)
            return metadata

        refuse_root = Blocked("Run as the rootless account.")
        with (patch.object(app_storage.os, "fstat", side_effect=stat_root_as_root),
              patch.object(app_storage, "writable_base", side_effect=[refuse_root, None]) as validate):
            self.assertEqual(app_storage.install_base(self.mount, 700), data)
        validate.assert_called_with(data, 700, owner=os.getuid())
        with (patch.object(app_storage.os, "fstat", side_effect=stat_root_as_root),
              patch.object(app_storage, "writable_base", side_effect=refuse_root),
              patch.object(app_storage, "mounted_id", side_effect=[700, 800])):
            with self.assertRaisesRegex(Blocked, "Storage mount changed"):
                app_storage.install_base(self.mount, 700)

    def test_compose_binds_model_cache_and_preserves_immich_backup_default(self):
        fixture = ROOT / "tests" / "apps" / "fixtures" / "immich-v4.0.0"
        upstream = (fixture / "docker-compose.yml").read_text()
        example = (fixture / "example.env").read_text()
        catalog = immich.load_catalog(ROOT / "catalog" / "immich")
        model = self.mount / "model-cache"
        rendered = immich.render_compose(upstream, catalog["images"], 2284, True, "1" * 32, model_cache=model)
        self.assertIn(b"source: ${MODEL_CACHE_LOCATION}", rendered)
        self.assertIn(b"target: /cache\n        bind:\n          create_host_path: false", rendered)
        self.assertIn(b"127.0.0.1:2284:2283", rendered)
        self.assertNotIn(b"model-cache:/cache", rendered)
        env = immich.render_env(example, self.mount / "library", self.mount / "database", True, "Etc/UTC",
                               model_cache=model)
        self.assertIn(f"MODEL_CACHE_LOCATION='{model}'".encode(), env)
        self.assertNotIn(b"IMMICH_CONFIG_BACKUP_DATABASE_ENABLED", env)


if __name__ == "__main__":
    unittest.main()
