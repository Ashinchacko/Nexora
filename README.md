# Nexora

Nexora is an Android home server manager for Arch Linux. This repository contains the [Android Demo](android/README.md) and the server installer. The future Go backend will live here and integrate with the existing Demo Mode interface.

## Server setup

Run the wizard on a booted Arch Linux server. An SSH session from a PC on the same LAN makes it easier to open NetBird’s browser sign-in link. A local terminal works too.

You need Bash, curl, jq, Internet access, and root or sudo privileges. Certificate and QR setup also use OpenSSL and qrencode. The wizard offers to install either of those packages when missing using the existing Arch package database. For a fresh NetBird install, it uses the official CLI installer and supports its Linux x86-64, i386, and ARM64 binary targets. Arch Linux ARM and Arch Linux 32 are eligible when the required packages and matching NetBird binary are available.

```sh
sudo pacman -S --needed curl jq openssl qrencode
bash install.sh
```

Set `NEXORA_SSH_DOC_URL` to supply a link for the SSH setup instructions. The installer confirms before starting, uses NetBird’s own browser authentication, and reuses an existing connection. It reports the verified address, FQDN, and session expiration when NetBird provides them. You can check the connection with `sudo netbird status` or inspect its fields with `sudo netbird status --json`. [NetBird installation guide](https://docs.netbird.io/get-started/install)

### Optional Cloud Management API

The wizard explains how to create a dedicated service user with an Admin access token. Paste the token into its hidden prompt. It checks read access to groups and verifies the server peer against the NetBird IP and FQDN. A successful read does not establish write permissions. The wizard asks separately before disabling periodic login expiration for the verified server peer and confirms the result with a read back. [NetBird service-user and token guide](https://docs.netbird.io/manage/public-api)

If you approve persistence, the validated token is written atomically to `/etc/nexora/credentials/netbird-api-token`. The credential directory is root-owned with mode `0700` and the file has mode `0600`. The future unprivileged Go service can receive it with systemd `LoadCredential=netbird-api-token:/etc/nexora/credentials/netbird-api-token` and read `netbird-api-token` under its `CREDENTIALS_DIRECTORY`. The token stays out of Android, Git, process arguments, and installer output.

Rerun the wizard to check a partially completed setup or replace a token after it has been validated. It leaves existing connectivity in place and asks before writing credentials or changing the peer. Stage 1 does not configure sshd, NetBird policies, or enroll other devices.

### Local TLS and terminal pairing

Stage 2 follows the manually validated OpenSSL flow. It generates one P-256 CA per installation for 1,825 days with `openssl req -new -x509`. It uses a separate P-256 server key, a request from `openssl req -new`, and `openssl x509 -req -CAcreateserial` to issue the 90-day server certificate. The certificate SAN contains the connected NetBird IPv4 address and the NetBird FQDN when available. A long FQDN still appears in the DNS SAN even when OpenSSL requires the shorter IP as the common name. Verification covers the TLS server purpose, trust chain, IP, optional DNS name, validity, and matching keys.

| Files | Location |
| --- | --- |
| Public CA, server certificate, and server private key | `/etc/nexora/tls/` |
| CA signing key and serial | `/var/lib/nexora/pki/` |

The wizard stages material privately and installs it after verification. Private keys use mode `0600`. The signing key stays under root-only access. Reruns reuse valid material for the current address. If existing files fail verification, restore the matching files before retrying. The wizard preserves the existing CA.

The installer displays the endpoints and the normalized SHA-256 fingerprint reported by `openssl x509 -noout -fingerprint -sha256` on the public CA certificate. The version 1 QR contains only the server HTTPS address on port `8443` and that CA fingerprint. It renders in the terminal with `qrencode -t ANSIUTF8 -m 4` and falls back to UTF8. Run `NEXORA_QR_FORMAT=UTF8 bash install.sh` to select that format directly. The address and fingerprint are also printed as text.

Go HTTPS hosting and Android pairing are future stages. Planned renewal includes a 30-day lead time, expiration notifications, automatic renewal, manual renewal from the Android administrator tab, and emergency renewal over SSH. Renewal will preserve the original CA and fingerprint.

## Installer checks

```sh
bash -n install.sh
shellcheck install.sh tests/install-test.sh tests/install-tls-test.sh
bash tests/install-test.sh
bash tests/install-tls-test.sh
```

The fixtures use simulated NetBird and Management API responses. TLS checks run the real OpenSSL and qrencode in temporary directories. See the [handoff](NEXORA_CONTEXT.md) for verification status.
