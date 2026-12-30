import importlib.machinery
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

script = Path(__file__).resolve().parents[2] / "deploy/ssh/nexora-setup"
loader = importlib.machinery.SourceFileLoader("nexora_setup", str(script))
spec = importlib.util.spec_from_loader(loader.name, loader)
setup = importlib.util.module_from_spec(spec)
loader.exec_module(setup)


class SshSetupTest(unittest.TestCase):
    def test_arch_listener_with_mixed_case_and_systemd_key_provider(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            host = home / "HostKey"
            subprocess.run([setup.SSH_KEYGEN, "-q", "-t", "ed25519", "-N", "", "-f", host], check=True)
            user = SimpleNamespace(pw_dir=str(home), pw_name="local", pw_uid=1000)
            lines = f"""Port 22
ListenAddress 100.64.0.1:22
PermitRootLogin prohibit-password
PubkeyAuthentication yes
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitTTY yes
StrictModes yes
ForceCommand none
ChrootDirectory none
AuthenticationMethods any
HostKeyAlgorithms ssh-ed25519
PubkeyAcceptedAlgorithms ssh-ed25519
AuthorizedKeysCommand /usr/bin/userdbctl ssh-authorized-keys %u
AuthorizedKeysCommandUser root
AuthorizedKeysFile .ssh/PhoneKeys
HostKey {host}
Subsystem sftp internal-sftp
"""
            original = setup.command
            def read_config(program, *args, **options):
                if program == setup.SSHD:
                    return lines if "-T" in args else ""
                return original(program, *args, **options)

            with patch.object(setup, "command", side_effect=read_config):
                args = (user, "100.64.0.2", "100.64.0.1", 22)
                path, fingerprint, sftp = setup.check_config(*args)
                self.assertEqual(path, home / ".ssh/PhoneKeys")
                self.assertTrue(fingerprint.startswith("SHA256:"))
                self.assertTrue(sftp)
                with self.assertRaises(ValueError):
                    setup.check_config(*args, setup.MANAGED_CONFIG)
                for value in ("PermitRootLogin yes", "PasswordAuthentication yes",
                              "AuthorizedKeysCommand /custom/provider", "AuthorizedKeysFile none",
                              "AuthorizedKeysCommandUser local", "PermitTTY no"):
                    previous = lines
                    lines += value + "\n"
                    with self.subTest(value=value), self.assertRaises(ValueError):
                        setup.check_config(*args)
                    lines = previous

    def test_sftp_config_inventory(self):
        with tempfile.TemporaryDirectory() as directory:
            external = Path(directory) / "sftp-server"
            external.touch(mode=0o700)
            self.assertTrue(setup.sftp_configured(["subsystem sftp internal-sftp", "subsystem example example"]))
            self.assertTrue(setup.sftp_configured([f"subsystem sftp {external} -R"]))
            self.assertFalse(setup.sftp_configured(["subsystem sftp internal-sftp", "maxsessions 0"]))
            self.assertFalse(setup.sftp_configured(["subsystem other internal-sftp"]))
            external.chmod(0o600)
            self.assertFalse(setup.sftp_configured([f"subsystem sftp {external}"]))

    def test_bootstrap_refuses_existing_listener_and_rolls_back_failed_start(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            ssh = base / "ssh"
            units = base / "units"
            ssh.mkdir()
            units.mkdir()
            existing = ssh / "ssh_host_ed25519_key"
            existing.write_text("fixture identity")
            config = ssh / "nexora-sshd.conf"
            unit = units / "nexora-sshd.service"
            calls = []

            def commands(program, *args):
                calls.append((program, args))
                if args[:2] == ("enable", "--now"):
                    raise subprocess.CalledProcessError(1, program)
                return ""

            def validate(user, peer, server, port, stage):
                self.assertIn("ListenAddress 100.64.0.1\n", stage.read_text())
                self.assertIn("PasswordAuthentication no\n", stage.read_text())
                self.assertIn(f"HostKey {existing}\n", stage.read_text())
                self.assertIn("Subsystem sftp internal-sftp\n", stage.read_text())
                return base / "authorized_keys", "fixture", True

            inactive = SimpleNamespace(returncode=1)
            user = SimpleNamespace(pw_name="local")
            with (patch.object(setup, "SSH_DIR", ssh),
                  patch.object(setup, "MANAGED_CONFIG", config),
                  patch.object(setup, "MANAGED_UNIT", unit),
                  patch.object(setup, "command", side_effect=commands),
                  patch.object(setup, "check_config", side_effect=validate),
                  patch.object(setup, "confirm", return_value=True),
                  patch.object(setup.subprocess, "run", return_value=inactive) as service):
                service.return_value = SimpleNamespace(returncode=0)
                with self.assertRaises(ValueError):
                    setup.bootstrap_listener(user, "100.64.0.2", "100.64.0.1", 22)
                self.assertEqual([], calls)
                service.return_value = inactive
                with self.assertRaises(subprocess.CalledProcessError):
                    setup.bootstrap_listener(user, "100.64.0.2", "100.64.0.1", 22)
            self.assertIn((setup.SYSTEMCTL, ("disable", "--now", unit.name)), calls)
            self.assertFalse(config.exists())
            self.assertFalse(unit.exists())
            self.assertEqual("fixture identity", existing.read_text())

    def test_register_repeat_list_and_remove_preserving_pc_key(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            keypair = base / "fixture"
            subprocess.run([setup.SSH_KEYGEN, "-q", "-t", "ed25519", "-N", "", "-f", str(keypair)], check=True)
            key, fingerprint = setup.validated_key(" ".join(keypair.with_suffix(".pub").read_text().split()[:2]))
            existing = b"# original comment\nssh-rsa previous-key pc\n"
            authorized = base / "authorized_keys"
            authorized.write_bytes(existing)
            authorized.chmod(0o600)
            user = SimpleNamespace(pw_name="local", pw_uid=os.getuid())
            with patch.object(setup, "enter_directory", side_effect=lambda *args: os.open(base, setup.DIR_FLAGS)):
                self.assertTrue(setup.operation("ssh-add-key", user, authorized, "100.64.0.2", key, ""))
                after = authorized.read_bytes()
                self.assertTrue(after.startswith(existing))
                self.assertTrue(setup.operation("ssh-add-key", user, authorized, "100.64.0.2", key, ""))
                self.assertEqual(after, authorized.read_bytes())
                with patch.object(setup, "say") as say:
                    self.assertTrue(setup.operation("ssh-list-keys", user, authorized, "", "", ""))
                    say.assert_called_once_with(f"{fingerprint}  nexora-android")
                with patch.object(setup, "prompt", return_value=""):
                    self.assertFalse(setup.operation("ssh-remove-key", user, authorized, "", "", fingerprint))
                with patch.object(setup, "prompt", return_value="yes"):
                    self.assertTrue(setup.operation("ssh-remove-key", user, authorized, "", "", fingerprint))
                self.assertEqual(existing, authorized.read_bytes())

    def test_reject_unsafe_key_and_authorized_keys_paths(self):
        for key in ("-----BEGIN OPENSSH PRIVATE KEY-----", "ssh-ed25519 junk\nhello",
                    'command="/bin/true" ssh-ed25519 junk', "ssh-ed25519 AA== nexora-android"):
            with self.subTest(key=key), self.assertRaises(ValueError):
                setup.validated_key(key)
        user = SimpleNamespace(pw_dir="/home/test", pw_name="test", pw_uid=1000)
        with self.assertRaises(ValueError):
            setup.key_path(user, {"authorizedkeysfile": "../admin/.ssh/authorized_keys"})
        self.assertEqual(Path("/home/test/custom/keys"),
                         setup.key_path(user, {"authorizedkeysfile": "%h/custom/keys"}))
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            fixture = base / "target"
            fixture.write_text("untouched")
            (base / "authorized_keys").symlink_to(fixture)
            fd = os.open(base, setup.DIR_FLAGS)
            try:
                with self.assertRaises(ValueError):
                    setup.read_keys(fd, "authorized_keys", user)
            finally:
                os.close(fd)
            self.assertEqual("untouched", fixture.read_text())


if __name__ == "__main__":
    unittest.main()
