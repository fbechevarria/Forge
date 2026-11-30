#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TC="$ROOT/.toolchain"

export JAVA_HOME="$TC/jdk-17"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="$TC/android-sdk"
export ANDROID_SDK_ROOT="$TC/android-sdk"

cd "$ROOT/android"
"$TC/gradle-8.10.2/bin/gradle" --no-daemon testDebugUnitTest bundleRelease
ls -lh "$ROOT/android/app/build/outputs/bundle/release/app-release.aab"

