# Nexora SSH terminal

The Android Terminal connects to OpenSSH on the paired server’s NetBird IPv4 address. Nexora administrator authentication opens the terminal screen. OpenSSH authenticates a separate Linux account with the phone’s Ed25519 key. The shell runs with that account’s existing permissions, including any existing interactive sudo rules.

## Authorize a phone

1. Install the Android APK. Use the [local Android build instructions](../android/README.md) or the download URL provided by your installer operator.
2. Connect the phone to NetBird. On Nexora’s pairing screen, open **SSH key setup**, generate an Ed25519 key, then copy or share its public key.
3. In the Arch installer, complete or skip the storage stage. Opt into **Nexora SSH terminal setup**. Choose an existing non-root Linux account with a login shell and enter the phone’s NetBird IPv4 address. Check the fingerprint and confirm registration.
4. Scan the installer’s final pairing QR. Sign in as the Nexora administrator and open **Terminal**.

The installer accepts a verified, key-only OpenSSH listener with an Ed25519 host key. On a fresh OpenSSH installation it can, with separate confirmation, enable a dedicated listener bound to the NetBird IPv4 address. An existing conflicting OpenSSH setup requires review from a console or existing administrative session. Configure the NetBird policy for the intended administrator peers and review overlapping rules before approving access. The public key is registered for the phone’s exact NetBird address with PTY enabled and forwarding restricted. If the phone’s NetBird address changes, an administrator must update its authorization.

## Register another phone through the installer

On the server, run `bash install.sh --ssh-add-key` from an updated checkout or select **Add phone SSH key** from the maintenance menu. The wizard refreshes the installed SSH helper, checks the registered NetBird address and pins the saved Linux account, port and host fingerprint when enrollment metadata exists. On earlier installations, enter the Linux username and SSH port when prompted. Supply the phone’s NetBird address and the public key copied from Nexora. Compare the displayed fingerprint with the phone and confirm.

This action adds a restricted entry alongside existing keys. It leaves the original installer enrollment record in place. The phone generates the private key in Nexora. The installer never needs the private key.

On existing system OpenSSH listeners the installer accepts a key-only non-root account with root password login disabled. It supports the standard Arch `/usr/bin/userdbctl ssh-authorized-keys %u` provider running as root alongside a per-user authorized keys file. A dedicated Nexora listener still requires `PermitRootLogin no`.

## Inspect or revoke later

```sh
sudo nexora-setup ssh-add-key
sudo nexora-setup ssh-list-keys
sudo nexora-setup ssh-remove-key
```

Use the account and Ed25519 host fingerprint printed by registration to update **Terminal options → SSH connection settings**. Confirm the fingerprint from the trusted server console. The settings retain the paired NetBird address. The same screen supports recovery from a legitimate server reinstall. A host-key mismatch blocks the connection until the trusted fingerprint is updated.

The utility needs Python and OpenSSH. If you skipped installer SSH setup, install those packages and configure a suitable OpenSSH listener before registering the first key.

Removing an Android key locally leaves its public key authorized on the server. Revoke the exact fingerprint using `ssh-remove-key`. Keep a separate administrative path before removing a last key. The utility preserves existing entries and only removes exact Nexora-managed registrations.

## Using the terminal

The emulator supports UTF-8, interactive full-screen programs, arrow keys, Tab and Ctrl combinations. Multi-line paste asks for confirmation. The session stays open while switching Nexora tabs. It closes on sign-out, loss of access or when the app goes to the background. Use a server-side session manager such as tmux if work must survive reconnection. Closing a connection clears its unsent input. Terminal contents and commands are held in memory.

Nexora uses [mwiede JSch](https://github.com/mwiede/jsch) for SSH, [Bouncy Castle](https://www.bouncycastle.org/java.html) for Ed25519 operations on supported Android versions, and [ConnectBot’s terminal library](https://central.sonatype.com/artifact/org.connectbot/termlib/0.2.0) for interactive PTY rendering. The device key is encrypted by Android Keystore-backed AES-GCM and stored outside Android backups. Only the public key can be shared.

The Files tab reuses this device key over a separate SFTP connection after Android screen-lock confirmation. Fresh Nexora-managed OpenSSH instances provide `internal-sftp`. For an existing installation, the installer checks effective subsystem configuration and reports any missing SFTP support without changing the daemon. [Native Files setup](file-management.md#native-sftp-on-android)
