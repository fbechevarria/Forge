#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TC="$ROOT/.toolchain"
ADB="$TC/android-sdk/platform-tools/adb"
APK="$ROOT/android/app/build/outputs/apk/debug/app-debug.apk"

export JAVA_HOME="$TC/jdk-17"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="$TC/android-sdk"
export ANDROID_SDK_ROOT="$TC/android-sdk"

cd "$ROOT/android"
"$TC/gradle-8.10.2/bin/gradle" --no-daemon testDebugUnitTest assembleDebug
ls -lh "$APK"

# Auto-install and launch on connected Android device if present
if [ -x "$ADB" ]; then
  DEVICE=$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1; exit}')
  if [ -n "$DEVICE" ]; then
    echo "Installing APK to device $DEVICE..."
    "$ADB" -s "$DEVICE" install -r "$APK"
    "$ADB" -s "$DEVICE" shell am start -n com.forge.creator51/com.forge.creator5.MainActivity >/dev/null 2>&1 || true
    echo "Launched Forge on $DEVICE!"
  else
    echo "No authorized ADB device connected (skipping install)."
  fi
fi
