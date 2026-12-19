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
