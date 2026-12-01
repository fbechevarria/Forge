#!/usr/bin/env bash
set -euo pipefail

ABI="${ANDROID_ABI:-arm64-v8a}"
API_LEVEL="${ANDROID_API:-26}"
OUT_DIR="${OUT_DIR:-/out}"
TOOLCHAIN="${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake"

echo "=== Building CuraEngine 4.13.1 for Android (${ABI}, API ${API_LEVEL}) ==="

# 1. Build bundled Clipper (polyclipping) if present in CuraEngine/libs/clipper
# CuraEngine 4.13.1 ships with its own clipper/libs or uses polyclipping; configure with ARCUS=OFF
# Android Bionic includes pthreads in libc (no separate -lpthread)
sed -i 's/target_link_libraries(CuraEngine _CuraEngine pthread)/target_link_libraries(CuraEngine _CuraEngine)/g' /build/CuraEngine/CMakeLists.txt || true
sed -i 's/ pthread//g' /build/CuraEngine/CMakeLists.txt || true

mkdir -p /build/out-build
cd /build/out-build

cmake /build/CuraEngine \
  -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="${TOOLCHAIN}" \
  -DANDROID_ABI="${ABI}" \
  -DANDROID_PLATFORM="android-${API_LEVEL}" \
  -DANDROID_STL=c++_static \
  -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
  -DCMAKE_BUILD_TYPE=Release \
  -DENABLE_ARCUS=OFF \
  -DENABLE_OPENMP=OFF \
  -DENABLE_MORE_COMPILER_OPTIMIZATION_FLAGS=OFF \
  -DBUILD_TESTS=OFF \
  -DRapidJSON_INCLUDE_DIRS="/build/rapidjson/include" \
  -DStb_INCLUDE_DIRS="/build" \
  -DCMAKE_CXX_FLAGS="-O3 -fPIE" \
  -DCMAKE_EXE_LINKER_FLAGS="-pie -Wl,-z,max-page-size=16384"

ninja CuraEngine

mkdir -p "${OUT_DIR}/${ABI}"
# Packaged as libcuraengine.so so Android extracts it into nativeLibraryDir with +x permissions
cp /build/out-build/CuraEngine "${OUT_DIR}/${ABI}/libcuraengine.so"
"${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" "${OUT_DIR}/${ABI}/libcuraengine.so"

ls -lh "${OUT_DIR}/${ABI}/libcuraengine.so"
echo "=== Done! Output written to ${OUT_DIR}/${ABI}/libcuraengine.so ==="

