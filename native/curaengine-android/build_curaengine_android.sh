#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
JNILIBS_DIR="${REPO_ROOT}/android/app/src/main/jniLibs"

echo "Building Docker image forge-curaengine-ndk..."
docker build -t forge-curaengine-ndk "${SCRIPT_DIR}"

mkdir -p "${JNILIBS_DIR}"
echo "Cross-compiling CuraEngine for Android arm64-v8a..."
docker run --rm \
  -e ANDROID_ABI=arm64-v8a \
  -e ANDROID_API=26 \
  -v "${JNILIBS_DIR}:/out" \
  forge-curaengine-ndk

echo "Success! Binary ready at ${JNILIBS_DIR}/arm64-v8a/libcuraengine.so"

