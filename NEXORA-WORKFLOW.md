# Nexora development workflow

## Android Demo

The current product is the offline Android demo in `android/`. Use a debug build and select **Demo accounts** on the sign-in screen to fill the mock administrator account. [Android README](android/README.md)

Run the debug build and JVM tests from the repository root.

```sh
./tools/nexora-build.sh :app:assembleDebug :app:testDebugUnitTest
```

Keep the simulated Home, Apps, System, Files, and Terminal flows usable offline. Record build, test, and device results separately in [NEXORA_CONTEXT.md](NEXORA_CONTEXT.md).

## Backend rebuild

The future backend script belongs in this repository, alongside `android/`. The rebuild will define its own interface. Once Android consumes shared data, update the backend script, Android models and tests together for changes to that interface.

## Stage 1 installer work plan

**Status:** Implemented and fixture-verified on `master`. This installer is separate from the Android runtime. Future integrations will use the existing Demo Mode interface.

| File | Stage 1 change |
| --- | --- |
| `install.sh` | Add the interactive Arch Linux preflight, native NetBird installer and SSO flow, optional Cloud Management API validation and credential storage, and consent-based per-peer session settings. |
| `tests/install-test.sh` | Exercise existing and fresh installations, dependencies, API errors, identity checks, declined and accepted updates, and interruption using local fixtures. |
| `README.md` | Document prerequisites, installer usage, credential handling and scope. |
| `NEXORA_CONTEXT.md` | Record the implemented boundaries, test evidence and remaining work. |

Use the official NetBird installer for a fresh native installation. Preserve existing NetBird connections. Use read requests to verify the Cloud token and the local peer. Re-read the peer before an approved update, preserve the other writable settings, and confirm the resulting state. Keep credential input and storage outside the Android application and the repository. Go deployment, TLS setup, Android changes, and access policy management are later work.

Verification passed with Bash syntax checks, ShellCheck, 20 installer fixture scenarios, and the original Android build and 105 JVM tests. Live Arch installation and real-account Management API acceptance remain pending. See the [installer usage](README.md#server-setup) and [project handoff](NEXORA_CONTEXT.md#server-installer).

## Stage 2 installer work plan

**Status:** Implemented and fixture-verified on `master`. Phase 2 follows the manually validated P-256 OpenSSL and terminal qrencode workflow.

| File | Stage 2 change |
| --- | --- |
| `install.sh` | Check OpenSSL and qrencode, prepare and verify local TLS files using the connected NetBird identity, and print the public pairing payload in the terminal. |
| `tests/install-tls-test.sh` | Check the TLS and QR paths in isolated directories using the installed OpenSSL and qrencode. |
| `README.md`, `NEXORA_CONTEXT.md` | Record the validated commands, key locations, pairing data, verification, and future renewal work. |

Current scope is certificate files and front-end-independent pairing information. The Go HTTPS service, Android pairing, and renewal services are later phases.

Verification passed with Bash syntax checks, ShellCheck, 20 Stage 1 fixtures, and nine isolated TLS fixtures with the real OpenSSL and qrencode binaries. The implementation was not rerun on the live server.
