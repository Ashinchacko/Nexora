#!/usr/bin/env bash
# Shared Nexora build entry point. Serializes Gradle so parallel agents never collide.
set -u
ROOT="/home/strangeship/Home Server"
cd "$ROOT/android" || exit 2
export GRADLE_USER_HOME="$ROOT/.gradle-home"
export JAVA_HOME="$HOME/.local/opt/android-studio/jbr"
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_SDK_ROOT="$HOME/Android/Sdk"
mkdir -p "$ROOT/.tmp-inspect"
exec flock "$ROOT/.tmp-inspect/build.lock" ./gradlew --offline --console=plain "$@"
