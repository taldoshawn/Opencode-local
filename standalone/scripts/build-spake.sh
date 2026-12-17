#!/usr/bin/env bash
set -euo pipefail
APP=$(cd -- "$(dirname -- "$0")/../.." && pwd)
: "${BORINGSSL_SOURCE:?Set AOSP external/boringssl android-13.0.0_r1 checkout}"
: "${GOOGLETEST_SOURCE:?Set googletest release-1.11.0 checkout}"
: "${JAVA_HOME:?Set JDK 17}"
: "${GO_EXECUTABLE:?Set Go 1.23.12 executable}"
if [[ "${SPAKE_HOST_ONLY:-0}" == 1 ]]; then
 HOST_CC=${CC:-clang}
 HOST_CXX=${CXX:-clang++}
else
 : "${ANDROID_NDK_HOME:?Set NDK r27c}"
 HOST_CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/clang"
 HOST_CXX="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/clang++"
fi
test "$(git -C "$BORINGSSL_SOURCE" rev-parse HEAD)" = 8e53732cc1f8491dd242e52048bcf40d162e43a0
test "$(git -C "$GOOGLETEST_SOURCE" rev-parse HEAD)" = e2239ee6043f73722e7aa812a459f54a28552929
mkdir -p "$BORINGSSL_SOURCE/src/third_party/googletest"
cp -a "$GOOGLETEST_SOURCE/googletest/." "$BORINGSSL_SOURCE/src/third_party/googletest/"
CMAKE=${CMAKE:-cmake}
NINJA=${NINJA:-ninja}
BUILD="$APP/.local/spake-build"
mkdir -p "$BUILD" "$APP/.local/native-host"
export GOCACHE="$BUILD/go-cache" GOPATH="$BUILD/go-path" GOTOOLCHAIN=local
"$CMAKE" -S "$BORINGSSL_SOURCE/src" -B "$BUILD/host" -G Ninja -DCMAKE_MAKE_PROGRAM="$NINJA" -DGO_EXECUTABLE="$GO_EXECUTABLE" \
 -DCMAKE_C_COMPILER="$HOST_CC" -DCMAKE_CXX_COMPILER="$HOST_CXX" \
 -DCMAKE_BUILD_TYPE=Release -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DCMAKE_C_FLAGS='-ffunction-sections -fdata-sections'
"$CMAKE" --build "$BUILD/host" --target crypto -j 2
c++ -shared -fPIC -O2 -fno-exceptions -fno-rtti -fvisibility=hidden \
 -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I"$BORINGSSL_SOURCE/src/include" \
 "$APP/standalone/native/spake/jni.cpp" "$BUILD/host/crypto/libcrypto.a" \
 -Wl,--exclude-libs,ALL -Wl,--gc-sections -lpthread -o "$APP/.local/native-host/libocspake.so"
if [[ "${SPAKE_HOST_ONLY:-0}" == 1 ]]; then exit 0; fi
for ABI in arm64-v8a x86_64; do
 "$CMAKE" -S "$BORINGSSL_SOURCE/src" -B "$BUILD/$ABI" -G Ninja -DCMAKE_MAKE_PROGRAM="$NINJA" -DGO_EXECUTABLE="$GO_EXECUTABLE" \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" -DANDROID_ABI="$ABI" \
  -DANDROID_PLATFORM=android-33 -DCMAKE_BUILD_TYPE=Release -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
  -DCMAKE_C_FLAGS='-ffunction-sections -fdata-sections'
 "$CMAKE" --build "$BUILD/$ABI" --target crypto -j 2
 case "$ABI" in arm64-v8a) TRIPLE=aarch64-linux-android33;; x86_64) TRIPLE=x86_64-linux-android33;; esac
 mkdir -p "$APP/app/src/main/jniLibs/$ABI"
 "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/$TRIPLE-clang++" \
  -shared -fPIC -O2 -fno-exceptions -fno-rtti -fvisibility=hidden -static-libstdc++ \
  -I"$BORINGSSL_SOURCE/src/include" "$APP/standalone/native/spake/jni.cpp" "$BUILD/$ABI/crypto/libcrypto.a" \
  -Wl,--exclude-libs,ALL -Wl,--gc-sections -Wl,-z,max-page-size=16384 \
  -o "$APP/app/src/main/jniLibs/$ABI/libocspake.so"
 "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" "$APP/app/src/main/jniLibs/$ABI/libocspake.so"
done
