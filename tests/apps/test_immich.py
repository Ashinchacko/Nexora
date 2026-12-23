import copy
from pathlib import Path
import stat
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from urllib.request import Request


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "deploy" / "apps"))
import immich


CATALOG_DIR = ROOT / "catalog" / "immich"
FIXTURES = Path(__file__).parent / "fixtures" / "immich-v4.0.0"
INSTALLATION = "abcdef0123456789" * 2


def fixture_download(asset):
    data = (FIXTURES / asset["url"].rsplit("/", 1)[1]).read_bytes()
    return immich.verify_asset(asset, data)


class ImmichReleaseTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.project = Path(temporary.name)
        patcher = patch.object(immich, "download_asset", side_effect=fixture_download)
        self.download = patcher.start()
        self.addCleanup(patcher.stop)

    def prepare(self, machine_learning=True, media_path=Path("/mnt/App Data+/immich/media"), port=2283):
        immich.prepare_release(
            CATALOG_DIR,
            self.project,
            media_path,
            Path("/mnt/ssd/immich-db"),
            port,
            machine_learning,
            "Etc/GMT+4",
            INSTALLATION,
        )

    def test_renders_the_reviewed_release_with_machine_learning(self):
        self.prepare()
        compose = (self.project / "compose.yaml").read_text()
        env = (self.project / ".env").read_text()
        password = (self.project / ".db-password").read_text().strip()
        catalog = immich.load_catalog(CATALOG_DIR)
        self.assertRegex(password, r"^[0-9a-f]{48}$")
        self.assertNotIn(password, compose + env)
        self.assertNotIn("DB_PASSWORD=", env)
        self.assertIn("name: nexora-immich\n", compose)
        self.assertIn("      - '127.0.0.1:2283:2283'", compose)
        self.assertEqual(compose.count("    ports:"), 1)
        self.assertEqual(compose.count("create_host_path: false"), 2)
        self.assertEqual(compose.count('    restart: "no"'), 4)
        services, network = compose.split("\nnetworks:\n", 1)
        self.assertEqual(services.count(f'io.nexora.installation: "{INSTALLATION}"'), 4)
        self.assertEqual(services.count('io.nexora.app: "immich"'), 4)
        self.assertIn(f'name: "nexora-immich-{INSTALLATION}-default"', network)
        self.assertIn(f'io.nexora.installation: "{INSTALLATION}"', network)
        self.assertIn('io.nexora.app: "immich"', network)
        self.assertEqual(compose.count("healthcheck:"), 4)
        self.assertEqual(compose.count(f"./.db-password:{immich.PASSWORD_MOUNT}:ro"), 2)
        self.assertIn(f"DB_PASSWORD_FILE: {immich.PASSWORD_MOUNT}", compose)
        self.assertIn(f"POSTGRES_PASSWORD_FILE: {immich.PASSWORD_MOUNT}", compose)
        for image in catalog["images"].values():
            self.assertIn(f"image: {image}", compose)
        self.assertIn("- ./cache:/cache", compose)
        self.assertIn("- model-cache:/cache", compose)
        self.assertIn("source: ${DB_DATA_LOCATION}\n        target: /var/lib/postgresql/data", compose)
        self.assertIn("POSTGRES_INITDB_ARGS: '--data-checksums'", compose)
        self.assertIn("UPLOAD_LOCATION='/mnt/App Data+/immich/media'", env)
        self.assertIn("DB_DATA_LOCATION='/mnt/ssd/immich-db'", env)
        self.assertIn("IMMICH_VERSION=v4.0.0", env)
        self.assertIn("TZ=Etc/GMT+4", env)
        self.assertNotIn("IMMICH_CONFIG_BACKUP_DATABASE_ENABLED", env)
        self.assertNotIn("IMMICH_CONFIG_MACHINE_LEARNING_ENABLED=false", env)
        for name in immich.PROJECT_FILES:
            self.assertEqual(stat.S_IMODE((self.project / name).stat().st_mode), 0o600)

    def test_disables_machine_learning_in_compose_and_application(self):
        self.prepare(machine_learning=False, port=12283)
        compose = (self.project / "compose.yaml").read_text()
        self.assertIn("'127.0.0.1:12283:2283'", compose)
        self.assertNotIn("immich-machine-learning:", compose)
        self.assertNotIn("model-cache", compose)
        self.assertEqual(compose.count("healthcheck:"), 3)
        self.assertEqual(immich.services(False), ("immich-server", "redis", "database"))
        self.assertIn("IMMICH_CONFIG_MACHINE_LEARNING_ENABLED=false", (self.project / ".env").read_text())

    def test_retains_secret_and_rejects_changed_options(self):
        self.prepare()
        initial = {name: (self.project / name).read_bytes() for name in immich.PROJECT_FILES}
        self.prepare()
        with self.assertRaisesRegex(ValueError, "settings unexpectedly changed"):
            self.prepare(port=2284)
        with self.assertRaisesRegex(ValueError, "settings unexpectedly changed"):
            self.prepare(media_path=Path("/mnt/other"))
        self.assertEqual(initial, {name: (self.project / name).read_bytes() for name in immich.PROJECT_FILES})

    def test_recovers_from_interrupted_file_creation_without_rotating_secret(self):
        original = immich.write_new_file

        def interrupted_write(path, data, installation):
            if path.name == "compose.yaml":
                raise OSError("interrupted")
            original(path, data, installation)

        with patch.object(immich, "write_new_file", side_effect=interrupted_write):
            with self.assertRaisesRegex(OSError, "interrupted"):
                self.prepare()
        password_path = self.project / ".db-password"
        secret = password_path.read_bytes()
        staged = self.project / f".nexora-{INSTALLATION}-interrupted"
        staged.hardlink_to(password_path)
        other = self.project / ".nexora-another-job"
        other.touch(mode=0o600)
        self.prepare()
        self.assertFalse(staged.exists())
        self.assertTrue(other.exists())
        self.assertEqual(secret, password_path.read_bytes())

    def test_refuses_missing_secret_after_configuration(self):
        self.prepare()
        (self.project / ".db-password").unlink()
        with self.assertRaisesRegex(ValueError, "secret is missing"):
            self.prepare()
        self.assertFalse((self.project / ".db-password").exists())

    def test_refuses_existing_symlink_and_insecure_secret_permissions(self):
        env = self.project / ".env"
        env.symlink_to(self.project / "absent")
        with self.assertRaises(OSError):
            self.prepare()
        self.assertTrue(env.is_symlink())
        env.unlink()
        self.prepare()
        (self.project / ".db-password").chmod(0o644)
        with self.assertRaisesRegex(ValueError, "not private"):
            self.prepare()

    def test_bad_asset_leaves_project_empty(self):
        def changed(asset):
            data = (FIXTURES / asset["url"].rsplit("/", 1)[1]).read_bytes()
            return immich.verify_asset(asset, data[:-1] + b"X")

        self.download.side_effect = changed
        with self.assertRaisesRegex(ValueError, "asset verification failed"):
            self.prepare()
        self.assertEqual(list(self.project.iterdir()), [])

    def test_changed_upstream_template_layout_is_rejected(self):
        def changed(asset):
            return fixture_download(asset).replace("    restart: always", "    restart: on-failure")

        self.download.side_effect = changed
        with self.assertRaisesRegex(ValueError, "Unexpected Immich restart policy"):
            self.prepare()
        self.assertEqual(list(self.project.iterdir()), [])

    def test_refuses_port_zero_or_path_that_can_inject_compose_syntax(self):
        with self.assertRaisesRegex(ValueError, "loopback port"):
            self.prepare(port=0)
        with self.assertRaisesRegex(ValueError, "storage path"):
            self.prepare(media_path=Path("/mnt/foo:/root:rw"))
        with self.assertRaisesRegex(ValueError, "storage path"):
            self.prepare(media_path=Path("/mnt/../foo"))
        self.download.assert_not_called()

    def test_catalog_refuses_urls_and_image_tags_outside_pinned_release(self):
        catalog = immich.load_catalog(CATALOG_DIR)
        for key, name, new_value in (
            ("assets", "example.env", dict(catalog["assets"]["example.env"], url="https://example.invalid/a")),
            ("images", "immich-server", catalog["images"]["immich-server"].replace(immich.VERSION, "release")),
        ):
            invalid = copy.deepcopy(catalog)
            invalid[key][name] = new_value
            with self.subTest(catalog_key=key):
                with patch.object(immich.json, "loads", return_value=invalid):
                    with self.assertRaises(ValueError):
                        immich.load_catalog(CATALOG_DIR)

    def test_download_redirect_is_limited_to_https_github_release_hosts(self):
        handler = immich.ReleaseRedirects()
        original = Request(immich.RELEASE_URL + "/example.env")
        target = "https://release-assets.githubusercontent.com/asset"
        self.assertEqual(handler.redirect_request(original, None, 302, None, {}, target).full_url, target)
        for target in (
            "http://release-assets.githubusercontent.com/asset",
            "https://release-assets.githubusercontent.com.example.invalid/asset",
            "https://example.invalid/asset",
            "https://user:password@github.com/asset",
            "https://github.com:444/asset",
        ):
            with self.subTest(target=target), self.assertRaisesRegex(ValueError, "outside GitHub"):
                handler.redirect_request(original, None, 302, None, {}, target)


if __name__ == "__main__":
    unittest.main()
