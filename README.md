# Nexora

Nexora is an Android home server manager for Arch Linux. This repository contains the [Android Demo](android/README.md) and the first stage of server setup. The future Go backend will live here and integrate with the existing Demo Mode interface.

## Server setup

Run the wizard on a booted Arch Linux server. An SSH session from a PC on the same LAN makes it easier to open NetBird’s browser sign-in link. A local terminal works too.

You need Bash, curl, jq, Internet access, and root or sudo privileges. For a fresh NetBird install, the wizard uses the official CLI installer and supports its Linux x86-64, i386, and ARM64 binary targets. Arch Linux ARM and Arch Linux 32 are eligible when the required packages and matching NetBird binary are available. If curl or jq is missing, install the missing packages before running the wizard.

```sh
sudo pacman -S --needed curl jq
bash install.sh
```

Set `NEXORA_SSH_DOC_URL` to supply a link for the SSH setup instructions. The installer confirms before starting, uses NetBird’s own browser authentication, and reuses an existing connection. It reports the verified address, FQDN, and session expiration when NetBird provides them. You can check the connection with `sudo netbird status` or inspect its fields with `sudo netbird status --json`. [NetBird installation guide](https://docs.netbird.io/get-started/install)

### Optional Cloud Management API

The wizard explains how to create a dedicated service user with an Admin access token. Paste the token into its hidden prompt. It checks read access to groups and verifies the server peer against the NetBird IP and FQDN. A successful read does not establish write permissions. The wizard asks separately before disabling periodic login expiration for the verified server peer and confirms the result with a read back. [NetBird service-user and token guide](https://docs.netbird.io/manage/public-api)

If you approve persistence, the validated token is written atomically to `/etc/nexora/credentials/netbird-api-token`. The credential directory is root-owned with mode `0700` and the file has mode `0600`. The future unprivileged Go service can receive it with systemd `LoadCredential=netbird-api-token:/etc/nexora/credentials/netbird-api-token` and read `netbird-api-token` under its `CREDENTIALS_DIRECTORY`. The token stays out of Android, Git, process arguments, and installer output.

Rerun the wizard to check a partially completed setup or replace a token after it has been validated. It leaves existing connectivity in place and asks before writing credentials or changing the peer. Stage 1 does not configure sshd, NetBird policies, or enroll other devices. Go deployment, HTTPS setup, and Android integration are future stages.

## Installer checks

```sh
bash -n install.sh
shellcheck install.sh tests/install-test.sh
bash tests/install-test.sh
```

The fixtures use simulated NetBird and Management API responses. See the [handoff](NEXORA_CONTEXT.md) for verification status.
