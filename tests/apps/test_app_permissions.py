from pathlib import Path
import tempfile
import sys
import unittest
from unittest.mock import call, patch

import yaml

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "deploy/apps"))
import app_permissions
import app_storage
import immich
from app_common import Blocked


class AppPermissionTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.paths = {name: self.root / name for name in ("config", "database", "media", "model_cache")}
        for path in self.paths.values():
            path.mkdir(mode=0o700)
        self.config = self.paths["config"]
        self.images = immich.load_catalog(ROOT / "catalog/immich")["images"]
        self.compose = {"services": {service: {"image": image} for service, image in self.images.items()}}
        self.write_compose()

    def write_compose(self):
        (self.config / "compose.yaml").write_text(yaml.safe_dump(self.compose))
        (self.config / "compose.yaml").chmod(0o600)

    def test_read_identity_uses_exact_namespace_mapping_and_resolves_named_database_user(self):
        role = app_permissions.ROLES[1]
        with patch.object(app_permissions, "container_probe", return_value="780\n781\nMAP\nmatching") as probe:
            self.assertEqual(app_permissions.read_identity("podman", "image", role, "matching"), (780, 781))
            self.assertEqual(probe.call_args.args[-1], "postgres")
            with self.assertRaisesRegex(Blocked, "namespace"):
                app_permissions.read_identity("podman", "image", role, "other mapping")

    def test_prepare_repairs_only_the_denied_role_and_requires_probe_after_repair(self):
        repaired = []
        def probe(_podman, _image, script, *_arguments, user=None, mount=None, installation=None):
            self.assertIsNotNone(mount)
            if script == app_permissions.WRITE_PROBE and mount[0] == self.paths["database"]:
                self.assertEqual(user, (780, 781))
                if not repaired:
                    raise Blocked("fixture permissions denied")
        def repair(_podman, path, uid, gid):
            repaired.append(path)
            self.assertEqual((uid, gid), (780, 781))
        def identity(_podman, _image, role, _mapping, installation=None):
            return (780, 781) if role.path == "database" else (0, 0)
        with (patch.object(app_permissions, "run", return_value="verified map"),
              patch.object(app_permissions, "read_identity", side_effect=identity),
              patch.object(app_permissions, "container_probe", side_effect=probe) as checks,
              patch.object(app_permissions, "repair_directory", side_effect=repair)):
            app_permissions.prepare({"ml": True}, self.paths, self.config)
        self.assertEqual(repaired, [self.paths["database"]])
        self.assertEqual(checks.call_count, 6)

    def test_probe_labels_allow_abandoned_job_scoped_cleanup(self):
        identifier = "a" * 32
        with patch.object(app_permissions, "run", return_value="verified") as probe:
            app_permissions.container_probe("podman", "image", "true", installation=identifier)
        self.assertIn(f"io.nexora.installation={identifier}", probe.call_args.args)
        self.assertIn("io.nexora.temporary=storage-check", probe.call_args.args)
        self.assertNotIn("io.nexora.app=immich", probe.call_args.args)

    def test_unexpected_uid_namespace_override_and_unpinned_images_are_rejected(self):
        self.compose["services"]["database"]["userns_mode"] = "keep-id"
        self.write_compose()
        with self.assertRaisesRegex(Blocked, "namespace"):
            app_permissions.reviewed_images(self.config, True)
        del self.compose["services"]["database"]["userns_mode"]
        self.compose["services"]["database"]["image"] = "ghcr.io/immich-app/postgres:latest"
        self.write_compose()
        with self.assertRaisesRegex(Blocked, "digest"):
            app_permissions.reviewed_images(self.config, True)

    def test_repair_refuses_inode_replacement(self):
        folder = self.paths["database"]
        before = folder.stat()
        folder.rename(self.root / "saved")
        folder.mkdir(mode=0o700)
        with (patch.object(app_permissions.os, "getuid", return_value=0),
              patch.object(app_permissions.os, "fchown") as change):
            with self.assertRaisesRegex(Blocked, "changed"):
                app_permissions.repair_in_namespace(str(folder), before.st_dev, before.st_ino, 780, 781)
        change.assert_not_called()

    def test_app_data_fallback_does_not_replace_existing_files_directory(self):
        (self.root / "data").mkdir(mode=0o700)
        app_data = self.root / "app-data"
        app_data.mkdir(mode=0o700)
        root_stat = self.root.stat()
        fields = list(root_stat)
        fields[4] = 0
        root_info = type(root_stat)(fields)
        def fstat(fd):
            import os
            actual = actual_fstat(fd)
            return root_info if os.path.samestat(actual, root_stat) else actual
        actual_fstat = app_storage.os.fstat
        with (patch.object(app_storage, "mounted_id", return_value=5),
              patch.object(app_storage.os, "fstat", side_effect=fstat),
              patch.object(app_storage, "writable_base", side_effect=[
                  Blocked("root is protected"), Blocked("another account owns Files"), None
              ]) as writable):
            self.assertEqual(app_storage.install_base(self.root, 5), app_data)
        self.assertEqual(writable.call_args_list, [
            call(self.root, 5), call(self.root / "data", 5, owner=app_storage.os.getuid()),
            call(app_data, 5, owner=app_storage.os.getuid())
        ])

    def test_legacy_network_shape_and_new_job_labels_coexist(self):
        upstream = (ROOT / "tests/apps/fixtures/immich-v4.0.0/docker-compose.yml").read_text()
        identifier = "a" * 32
        args = (upstream, self.images, 2284, True, identifier)
        original = yaml.safe_load(immich.render_compose(*args))
        updated = yaml.safe_load(immich.render_compose(*args, owned_network=True))
        self.assertNotIn("networks", original)
        network = updated.pop("networks")["default"]
        self.assertEqual(network["name"], f"nexora-immich-{identifier}-default")
        self.assertEqual(network["labels"], {"io.nexora.app": "immich", "io.nexora.installation": identifier})
        self.assertEqual(updated, original)


if __name__ == "__main__":
    unittest.main()
